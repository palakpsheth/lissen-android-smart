package org.grakovne.lissen.content

import androidx.room.withTransaction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.content.cache.common.CHAPTER_FILE_OVERLAP_EPSILON
import org.grakovne.lissen.content.cache.common.findRelatedFiles
import org.grakovne.lissen.content.cache.common.reconcilingLocalFiles
import org.grakovne.lissen.content.cache.common.withFileAvailability
import org.grakovne.lissen.content.cache.persistent.LocalCacheRepository
import org.grakovne.lissen.content.cache.persistent.LocalCacheStorage
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.ordering.ChapterOrdering
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.normalize
import org.grakovne.lissen.domain.timelineEnd
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.playback.service.calculateChapterIndex
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

@Singleton
class LocalFirstBookReconciler
  internal constructor(
    private val localCacheRepository: LocalCacheRepository,
    private val preferences: LibraryPreferences,
    private val outboxGate: OutboxGate,
    private val cachedBookRepository: CachedBookRepository? = null,
    private val database: LocalCacheStorage? = null,
    private val isOnline: () -> Boolean = { true },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
  ) {
    @Inject
    constructor(
      localCacheRepository: LocalCacheRepository,
      preferences: LibraryPreferences,
      outboxGate: OutboxGate,
      cachedBookRepository: CachedBookRepository,
      database: LocalCacheStorage,
      networkService: NetworkService,
    ) : this(
      localCacheRepository = localCacheRepository,
      preferences = preferences,
      outboxGate = outboxGate,
      cachedBookRepository = cachedBookRepository,
      database = database,
      isOnline = networkService::isNetworkAvailable,
      ioDispatcher = Dispatchers.IO,
    )

    suspend fun fetchCachedBookPrepared(
      bookId: String,
      forceCache: Boolean = preferences.isForceCache(),
    ): DetailedItem? {
      val cached = localCacheRepository.fetchBook(bookId)?.takeIf { it.id == bookId } ?: return null
      val canonical = ChapterOrdering.canonical(cached)
      val merged = mergeLocalItemProgress(canonical)
      val reconciled = reconcileCachedAvailability(merged, forceCache = forceCache)
      return prepareForPlayback(
        canonical = reconciled,
        preserveFinishedProgress = false,
        reconcileDiskAvailability = false,
      ).fold(
        onSuccess = { it },
        onFailure = { null },
      )
    }

    suspend fun prepareServerBook(
      canonical: DetailedItem,
      preserveFinishedProgress: Boolean = false,
    ): OperationResult<DetailedItem> {
      val merged = mergeLocalItemProgress(canonical)
      return prepareForPlayback(
        canonical = merged,
        preserveFinishedProgress = preserveFinishedProgress,
        reconcileDiskAvailability = true,
      )
    }

    suspend fun withLatestProgress(item: DetailedItem): DetailedItem =
      ChapterOrdering
        .canonical(item)
        .let { mergeLocalItemProgress(it) }
        .let { prepareForPlayback(it, preserveFinishedProgress = false, reconcileDiskAvailability = true) }
        .fold(onSuccess = { it }, onFailure = { item })

    suspend fun reconcileServerBookFiles(remoteCanonical: DetailedItem): DetailedItem =
      withContext(ioDispatcher) {
        val cached =
          localCacheRepository
            .fetchBook(remoteCanonical.id)
            ?.takeIf { it.id == remoteCanonical.id }
            ?: return@withContext remoteCanonical
        remoteCanonical.reconcilingLocalFiles(cached) { fileId ->
          localCacheRepository.provideFileUri(remoteCanonical.id, fileId) != null
        }
      }

    suspend fun persistReconciledCachedBook(
      remote: DetailedItem,
      expectedGeneration: Long = outboxGate.generation(),
    ) {
      val books = cachedBookRepository ?: return
      withContext(ioDispatcher) {
        val _ =
          outboxGate.withDbLockIfGeneration(expectedGeneration) {
            val persistBlock: suspend () -> Unit = {
              val cached = localCacheRepository.fetchBook(remote.id)?.takeIf { it.id == remote.id }
              if (cached != null) {
                val canonicalRemote = ChapterOrdering.canonical(remote)
                val reconciled =
                  canonicalRemote.reconcilingLocalFiles(cached) { fileId ->
                    localCacheRepository.provideFileUri(remote.id, fileId) != null
                  }
                books.cacheBook(
                  book = reconciled.copy(progress = null),
                  fetchedChapters = emptyList(),
                  droppedChapters = emptyList(),
                )
              }
            }

            val db = database
            if (db != null) {
              db.withTransaction {
                outboxGate.withHeldLockInCurrentJob {
                  persistBlock()
                }
              }
            } else {
              persistBlock()
            }
          }
      }
    }

    private suspend fun reconcileCachedAvailability(
      canonical: DetailedItem,
      forceCache: Boolean,
    ): DetailedItem {
      val normalized = canonical.normalizedChapters()
      val availabilityReconciled = reconcileDiskAvailabilityIfLocal(normalized)
      val isPartialDownload = availabilityReconciled.chapters.any { !it.available }

      return if (isPartialDownload && !forceCache && isOnline()) {
        availabilityReconciled.copy(
          localProvided = false,
          chapters = availabilityReconciled.chapters.map { it.copy(available = true) },
        )
      } else {
        availabilityReconciled.copy(localProvided = true)
      }
    }

    private suspend fun prepareForPlayback(
      canonical: DetailedItem,
      preserveFinishedProgress: Boolean = false,
      reconcileDiskAvailability: Boolean = true,
    ): OperationResult<DetailedItem> {
      val normalized = canonical.normalizedChapters()
      val reconciled = if (reconcileDiskAvailability) reconcileDiskAvailabilityIfLocal(normalized) else normalized
      return moveToAvailableChapter(applyOrdering(reconciled)).map {
        trimProgress(it, preserveFinishedProgress = preserveFinishedProgress)
      }
    }

    private fun DetailedItem.normalizedChapters(): DetailedItem =
      chapters
        .normalize(files.sumOf { it.duration }.takeIf { it > 0.0 })
        .also { normalized ->
          if (normalized.report.changed) {
            Timber.w("Chapter timeline of $id normalized: ${normalized.report}")
          }
        }.chapters
        .let { copy(chapters = it) }

    /**
     * Cache rows are recorded per chapter while audio is stored per file: a chapter whose files are
     * all on the device is playable even when its own row is not marked cached. Server items already
     * carry the server's availability and are left untouched.
     */
    private suspend fun reconcileDiskAvailabilityIfLocal(item: DetailedItem): DetailedItem {
      if (!item.localProvided || item.files.isEmpty()) return item

      val relevantFileIds =
        item.chapters
          .flatMap { findRelatedFiles(it, item.files) }
          .mapTo(mutableSetOf()) { it.id }

      val fileAvailability =
        withContext(ioDispatcher) {
          relevantFileIds.associateWith { fileId -> localCacheRepository.provideFileUri(item.id, fileId) != null }
        }

      return item.copy(
        chapters =
          item.chapters.withFileAvailability(item.files, CHAPTER_FILE_OVERLAP_EPSILON) {
            fileAvailability[it] == true
          },
      )
    }

    private fun applyOrdering(detailedItem: DetailedItem): DetailedItem {
      val canonical = ChapterOrdering.canonical(detailedItem)
      if (detailedItem.libraryType == LibraryType.LIBRARY) return canonical

      val configuration = preferences.getEpisodeOrdering(detailedItem.id) ?: return canonical

      return ChapterOrdering.apply(canonical, configuration)
    }

    private fun moveToAvailableChapter(detailedItem: DetailedItem): OperationResult<DetailedItem> {
      if (detailedItem.chapters.isEmpty()) return OperationResult.Success(detailedItem)

      val position = detailedItem.progress?.currentTime ?: 0.0
      val currentChapter = calculateChapterIndex(detailedItem, position)

      if (detailedItem.chapters.getOrNull(currentChapter)?.available == true) {
        return OperationResult.Success(detailedItem)
      }

      // nothing on the device to move to: streaming and caching must stay possible
      val fallback =
        detailedItem.chapters
          .withIndex()
          .filter { it.value.available }
          .minByOrNull { abs(it.index - currentChapter) }
          ?.value
          ?: return OperationResult.Success(detailedItem)

      return OperationResult.Success(
        detailedItem.copy(
          progress =
            MediaProgress(
              currentTime = fallback.start,
              isFinished = false,
              lastUpdate = FALLBACK_PROGRESS_TIMESTAMP,
            ),
        ),
      )
    }

    private fun trimProgress(
      detailedItem: DetailedItem,
      preserveFinishedProgress: Boolean = false,
    ): DetailedItem {
      val progress = detailedItem.progress ?: return detailedItem
      val timelineEnd =
        detailedItem.chapters
          .timelineEnd()
          .takeIf { it > 0.0 }
          ?: detailedItem.files.sumOf { it.duration }

      if (progress.isFinished && preserveFinishedProgress) {
        val clampedTime =
          when {
            !progress.currentTime.isFinite() || progress.currentTime < 0.0 -> timelineEnd
            timelineEnd > 0.0 -> progress.currentTime.coerceIn(0.0, timelineEnd)
            else -> progress.currentTime
          }
        return detailedItem.copy(progress = progress.copy(currentTime = clampedTime))
      }

      return when {
        !progress.currentTime.isFinite() || progress.currentTime <= 0.0 -> {
          detailedItem.copy(progress = null)
        }

        progress.isFinished && (timelineEnd <= 0.0 || progress.currentTime >= timelineEnd) -> {
          detailedItem.copy(progress = null)
        }

        timelineEnd > 0.0 && progress.currentTime >= timelineEnd -> {
          detailedItem.copy(progress = progress.copy(currentTime = timelineEnd))
        }

        else -> {
          detailedItem
        }
      }
    }

    private suspend fun mergeLocalItemProgress(detailedItem: DetailedItem): DetailedItem {
      val cachedProgress = localCacheRepository.fetchPlayingItemProgress(detailedItem.id)
      val channelProgress =
        detailedItem.progress
          ?.takeUnless { it.currentTime <= 0 && localCacheRepository.isFinishedMarkDropPending(detailedItem.id) }

      val updatedProgress =
        listOfNotNull(cachedProgress, channelProgress)
          .maxByOrNull { it.lastUpdate }
          ?: return detailedItem

      Timber.d(
        """
        Merging local playback progress into channel-fetched:
            Channel Progress: $channelProgress
            Cached Progress: $cachedProgress
            Final Progress: $updatedProgress
        """.trimIndent(),
      )

      return detailedItem.copy(progress = updatedProgress)
    }

    private companion object {
      private const val FALLBACK_PROGRESS_TIMESTAMP = 946728000000L
    }
  }
