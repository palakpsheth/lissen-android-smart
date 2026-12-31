package org.grakovne.lissen.content.cache.persistent

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.NetworkTypeAutoCache
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.NetworkType
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.playback.MediaRepository
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@OptIn(UnstableApi::class)
class ContentAutoCachingService
  @Inject
  constructor(
    private val mediaRepository: MediaRepository,
    private val mediaProvider: LissenMediaProvider,
    private val downloadPreferences: DownloadPreferences,
    private val libraryPreferences: LibraryPreferences,
    private val networkService: NetworkService,
    private val downloadCoordinator: DownloadCoordinator,
    private val contentCachingManager: ContentCachingManager,
  ) : RunningComponent {
    internal var autoDownloadDelay: suspend (Long) -> Unit = { delay(it) }
    private var delayedJob: Job? = null
    private val scope =
      CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
          CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "Auto-caching coroutine failed, ignoring")
          },
      )

    override fun onCreate() {
      scope.launch {
        combine(
          mediaRepository.playingBook,
          mediaRepository.isPlaying,
          mediaRepository.currentChapterIndex,
        ) { playingItem: DetailedItem?, isPlaying: Boolean, chapterIndex: Int ->
          Triple(playingItem, isPlaying, chapterIndex)
        }.distinctUntilChanged { old, new ->
          old.first?.id == new.first?.id && old.second == new.second && old.third == new.third
        }.collectLatest { (playingItem, isPlaying, _) ->
          delayedJob?.cancel()
          delayedJob =
            try {
              updatePlaybackCache(playingItem, isPlaying)
            } catch (cancelled: CancellationException) {
              throw cancelled
            } catch (ex: Exception) {
              Timber.e(ex, "Auto-cache update failed for ${playingItem?.id}")
              null
            }
        }
      }
    }

    internal suspend fun updatePlaybackCache(
      playingItem: DetailedItem?,
      isPlaying: Boolean,
      delayed: Boolean = false,
    ): Job? {
      val playbackCacheOption = downloadPreferences.getAutoDownloadOption() ?: return null
      val playingMediaItem = playingItem ?: return null

      if (!canAutoCacheNow(playingMediaItem.id, isPlaying)) return null

      val playingItemLibraryType =
        playingMediaItem.libraryType
          ?: mediaProvider
            .providePreferredChannel()
            .fetchLibraries()
            .fold(
              onSuccess = { libraries -> libraries.find { it.id == playingMediaItem.libraryId }?.type },
              onFailure = { null },
            ) ?: return null

      val requestedLibraryType =
        downloadPreferences
          .getAutoDownloadLibraryTypes()
          .contains(playingItemLibraryType)

      if (!requestedLibraryType) return null

      val currentTotalPosition = mediaRepository.totalPosition.value

      if (contentCachingManager.isRequestedContentCached(playingMediaItem, playbackCacheOption, currentTotalPosition)) {
        Timber.d("Auto-cache skipped for ${playingMediaItem.id}: requested chapters already cached")
        return null
      }

      if (downloadPreferences.getAutoDownloadDelayed().not() || delayed) {
        if (!canAutoCacheNow(playingMediaItem.id, mediaRepository.isPlaying.value)) return null
        Timber.d("Auto-cache triggered for ${playingMediaItem.id}: option=$playbackCacheOption, position=${currentTotalPosition.toInt()}s")

        downloadCoordinator.enqueueBook(
          mediaItem = playingMediaItem,
          option = playbackCacheOption,
          currentPosition = currentTotalPosition,
          libraryType = playingItemLibraryType,
        )
        return null
      }

      Timber.d("Auto-cache delayed for ${playingMediaItem.id}: will retry in ${DELAY_TIME}ms")
      return scope.launch {
        val originalBookId = playingMediaItem.id
        autoDownloadDelay(DELAY_TIME)

        val currentPlaying = mediaRepository.playingBook.value
        if (currentPlaying?.id != originalBookId || !mediaRepository.isPlaying.value) return@launch

        try {
          updatePlaybackCache(currentPlaying, isPlaying = true, delayed = true)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (ex: Exception) {
          Timber.e(ex, "Delayed auto-cache update failed for $originalBookId")
        }
      }
    }

    private fun canAutoCacheNow(
      bookId: String,
      isPlaying: Boolean,
    ): Boolean {
      if (!isPlaying) return false
      if (libraryPreferences.isForceCache()) return false
      if (downloadCoordinator.isPaused(bookId)) return false
      if (downloadCoordinator.isScheduled(bookId)) return false
      if (!networkService.isNetworkAvailable()) return false
      val currentNetwork = networkService.getCurrentNetworkType() ?: return false
      return validNetworkType(currentNetwork, downloadPreferences.getAutoDownloadNetworkType())
    }

    private fun validNetworkType(
      current: NetworkType,
      required: NetworkTypeAutoCache,
    ): Boolean {
      val positiveNetworkTypes =
        when (required) {
          NetworkTypeAutoCache.WIFI_ONLY -> listOf(NetworkType.WIFI)
          NetworkTypeAutoCache.WIFI_OR_CELLULAR -> listOf(NetworkType.WIFI, NetworkType.CELLULAR)
        }

      return positiveNetworkTypes.contains(current)
    }

    companion object {
      private const val DELAY_TIME: Long = 30_000
    }
  }
