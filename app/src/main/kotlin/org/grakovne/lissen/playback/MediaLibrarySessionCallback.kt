package org.grakovne.lissen.playback

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.SystemClock
import android.util.LruCache
import android.view.KeyEvent
import android.view.KeyEvent.KEYCODE_HEADSETHOOK
import android.view.KeyEvent.KEYCODE_MEDIA_NEXT
import android.view.KeyEvent.KEYCODE_MEDIA_PAUSE
import android.view.KeyEvent.KEYCODE_MEDIA_PLAY
import android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
import android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.grakovne.lissen.BuildConfig
import org.grakovne.lissen.R
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.service.PlaybackService
import org.grakovne.lissen.playback.service.PlaybackSynchronizationService
import org.grakovne.lissen.playback.smart.ActiveMediaControllers
import org.grakovne.lissen.playback.smart.AmbientTailController
import org.grakovne.lissen.playback.smart.SmartSleepTelemetryRecorder
import org.grakovne.lissen.playback.smart.SmartSleepTimerService
import org.grakovne.lissen.util.listenableFuture
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds

@OptIn(UnstableApi::class)
@Singleton
class MediaLibrarySessionCallback
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val preferences: PlaybackPreferences,
    private val mediaRepository: MediaRepository,
    private val lissenMediaProvider: LissenMediaProvider,
    private val libraryTree: MediaLibraryTree,
    private val playbackSynchronizationService: PlaybackSynchronizationService,
    private val activeMediaControllers: ActiveMediaControllers,
    private val ambientTailController: AmbientTailController,
    private val smartSleepTimerService: SmartSleepTimerService,
    private val smartSleepTelemetryRecorder: SmartSleepTelemetryRecorder,
  ) : MediaLibraryService.MediaLibrarySession.Callback {
    @OptIn(DelicateCoroutinesApi::class)
    private val futureScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    @VisibleForTesting
    internal var elapsedRealtimeProvider: () -> Long = SystemClock::elapsedRealtime

    private val defaultRescueScope by lazy { CoroutineScope(Dispatchers.Main + SupervisorJob()) }
    private var deferredRescueCommitJob: Job? = null
    private var lastRescueTapElapsedMs: Long = Long.MIN_VALUE
    private var consumedDownKeyCode: Int? = null

    internal var searchCache = LruCache<String, ListenableFuture<List<MediaItem>>>(5)

    /** The bookmark press being handled, from creating the bookmark to the end of its confirmation. */
    private var bookmarkFeedback: Job? = null
    private var speedFeedback: Job? = null
    private var bookmarkConfirmation = false
    private var speedConfirmation = false
    private lateinit var feedbackScope: CoroutineScope

    internal fun observeMediaButtons(
      session: MediaSession,
      scope: CoroutineScope,
    ) {
      feedbackScope = scope
      bookmarkConfirmation = false
      speedConfirmation = false
      scope.launch(Dispatchers.Main) {
        try {
          preferences.seekTimeFlow
            .collect { refreshMediaButtons(session) }
        } finally {
          bookmarkFeedback?.cancel()
          speedFeedback?.cancel()
          bookmarkConfirmation = false
          speedConfirmation = false
        }
      }
    }

    private fun refreshMediaButtons(session: MediaSession) {
      session.setMediaButtonPreferences(mediaButtons())
    }

    private fun cyclePlaybackSpeed(session: MediaSession) {
      val currentSpeed = mediaRepository.playbackSpeed.value
      val nextSpeed = SPEED_ICONS.keys.firstOrNull { it > currentSpeed + 0.01f } ?: SPEED_ICONS.keys.first()
      mediaRepository.setPlaybackSpeed(nextSpeed)
      speedConfirmation = true
      refreshMediaButtons(session)
      speedFeedback?.cancel()
      speedFeedback =
        feedbackScope.launch(Dispatchers.Main) {
          delay(BUTTON_FEEDBACK_DURATION)
          speedConfirmation = false
          refreshMediaButtons(session)
        }
    }

    private fun searchFutureFor(query: String): ListenableFuture<List<MediaItem>> {
      val key = query.trim().lowercase()
      return synchronized(searchCache) {
        searchCache.get(key) ?: libraryTree
          .searchBooks(query)
          .also { searchCache.put(key, it) }
      }
    }

    override fun onMediaButtonEvent(
      session: MediaSession,
      controllerInfo: MediaSession.ControllerInfo,
      intent: Intent,
    ): Boolean {
      Timber.d("Executing media button event from: $controllerInfo")

      val keyEvent =
        intent
          .getParcelable<KeyEvent>(Intent.EXTRA_KEY_EVENT)
          ?: return super.onMediaButtonEvent(session, controllerInfo, intent)

      Timber.d("Got media key event: $keyEvent")

      if (isEarbudPauseKey(keyEvent.keyCode)) {
        handleEarbudPauseKey(session, keyEvent)?.let { return it }
      }

      if (keyEvent.keyCode == KEYCODE_MEDIA_PLAY) {
        handleEarbudPlayKey(keyEvent)?.let { return it }
      }

      if (keyEvent.action != KeyEvent.ACTION_DOWN) {
        return super.onMediaButtonEvent(session, controllerInfo, intent)
      }

      return when (keyEvent.keyCode) {
        KEYCODE_MEDIA_NEXT -> {
          mediaRepository.forward()
          true
        }

        KEYCODE_MEDIA_PREVIOUS -> {
          mediaRepository.rewind()
          true
        }

        else -> {
          super.onMediaButtonEvent(session, controllerInfo, intent)
        }
      }
    }

    private fun isEarbudPauseKey(keyCode: Int): Boolean =
      keyCode == KEYCODE_MEDIA_PAUSE ||
        keyCode == KEYCODE_MEDIA_PLAY_PAUSE ||
        keyCode == KEYCODE_HEADSETHOOK

    private fun handleEarbudPauseKey(
      session: MediaSession,
      keyEvent: KeyEvent,
    ): Boolean? {
      if (keyEvent.action == KeyEvent.ACTION_UP) {
        if (consumedDownKeyCode == keyEvent.keyCode) {
          consumedDownKeyCode = null
          return true
        }
        return null
      }

      if (keyEvent.action != KeyEvent.ACTION_DOWN) return null

      val nowMs = runCatching { elapsedRealtimeProvider() }.getOrDefault(0L)
      val withinDoubleTapWindow =
        lastRescueTapElapsedMs != Long.MIN_VALUE &&
          (nowMs - lastRescueTapElapsedMs) in 0L..DOUBLE_TAP_PAUSE_WINDOW_MS
      val hasPendingEarbudRescue = smartSleepTimerService.hasPendingEarbudRescue
      if (withinDoubleTapWindow && !hasPendingEarbudRescue) {
        deferredRescueCommitJob?.cancel()
        deferredRescueCommitJob = null
        lastRescueTapElapsedMs = Long.MIN_VALUE
      }
      val inDoubleTapWindow = withinDoubleTapWindow && hasPendingEarbudRescue
      val ambientActive = ambientTailController.isAmbientTailPlaying.value
      val canaryFadingActive = smartSleepTimerService.smartSleepPhase.value == SmartSleepPhase.CANARY_FADING

      if (keyEvent.repeatCount > 0) {
        return if (ambientActive || canaryFadingActive || inDoubleTapWindow || consumedDownKeyCode == keyEvent.keyCode) {
          true
        } else {
          null
        }
      }

      if (ambientActive) {
        consumedDownKeyCode = keyEvent.keyCode
        ambientTailController.stopAndRestorePausedBook(earlyStop = true)
        return true
      }

      if (inDoubleTapWindow) {
        consumedDownKeyCode = keyEvent.keyCode
        deferredRescueCommitJob?.cancel()
        deferredRescueCommitJob = null
        lastRescueTapElapsedMs = Long.MIN_VALUE
        smartSleepTelemetryRecorder.recordDiscreteEvent(SmartSleepEventType.EARBUD_DOUBLE_TAP_PAUSE)
        smartSleepTimerService.stopResetChime()
        session.player.pause()
        return true
      }

      if (canaryFadingActive) {
        val rescued = smartSleepTimerService.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, recordLearner = false)
        if (!rescued) {
          if (consumedDownKeyCode == keyEvent.keyCode) {
            consumedDownKeyCode = null
          }
          return null
        }
        consumedDownKeyCode = keyEvent.keyCode
        lastRescueTapElapsedMs = nowMs
        val rescueScope = if (::feedbackScope.isInitialized) feedbackScope else defaultRescueScope
        deferredRescueCommitJob?.cancel()
        deferredRescueCommitJob =
          rescueScope.launch(Dispatchers.Main) {
            delay(DEFERRED_RESCUE_COMMIT_MS)
            lastRescueTapElapsedMs = Long.MIN_VALUE
            smartSleepTimerService.commitDeferredEarbudRescue()
          }
        return true
      }

      if (consumedDownKeyCode == keyEvent.keyCode) {
        consumedDownKeyCode = null
      }
      return null
    }

    private fun handleEarbudPlayKey(keyEvent: KeyEvent): Boolean? {
      if (keyEvent.action == KeyEvent.ACTION_UP) {
        if (consumedDownKeyCode == KEYCODE_MEDIA_PLAY) {
          consumedDownKeyCode = null
          return true
        }
        return null
      }

      if (keyEvent.action != KeyEvent.ACTION_DOWN) return null

      val canaryFadingActive = smartSleepTimerService.smartSleepPhase.value == SmartSleepPhase.CANARY_FADING

      if (keyEvent.repeatCount > 0) {
        return if (canaryFadingActive || consumedDownKeyCode == KEYCODE_MEDIA_PLAY) {
          true
        } else {
          null
        }
      }

      if (canaryFadingActive) {
        val rescued = smartSleepTimerService.rescueFade(SmartSleepEventType.EARBUD_RESCUE_TAP, recordLearner = true)
        if (!rescued) {
          if (consumedDownKeyCode == keyEvent.keyCode) {
            consumedDownKeyCode = null
          }
          return null
        }
        consumedDownKeyCode = KEYCODE_MEDIA_PLAY
        return true
      }

      if (consumedDownKeyCode == keyEvent.keyCode) {
        consumedDownKeyCode = null
      }
      return null
    }

    private val prevChapterCommand by lazy { SessionCommand(PREV_CHAPTER_COMMAND, Bundle.EMPTY) }
    private val rewindCommand by lazy { SessionCommand(REWIND_COMMAND, Bundle.EMPTY) }
    private val forwardCommand by lazy { SessionCommand(FORWARD_COMMAND, Bundle.EMPTY) }
    private val nextChapterCommand by lazy { SessionCommand(NEXT_CHAPTER_COMMAND, Bundle.EMPTY) }
    private val speedCommand by lazy { SessionCommand(SPEED_COMMAND, Bundle.EMPTY) }
    private val bookmarkCommand by lazy { SessionCommand(BOOKMARK_COMMAND, Bundle.EMPTY) }

    private data class MediaButtonSpec(
      val icon: Icon,
      val command: SessionCommand,
      val displayName: String,
      val slot: Int,
    )

    private fun mediaButtons(): List<CommandButton> {
      val seekTime = preferences.getSeekTime()

      return listOf(
        MediaButtonSpec(
          icon = SKIP_BACK_ICONS[seekTime.rewind] ?: Icon(CommandButton.ICON_SKIP_BACK),
          command = rewindCommand,
          displayName = "Rewind",
          slot = CommandButton.SLOT_BACK,
        ),
        MediaButtonSpec(
          icon = SKIP_FORWARD_ICONS[seekTime.forward] ?: Icon(CommandButton.ICON_SKIP_FORWARD),
          command = forwardCommand,
          displayName = "Forward",
          slot = CommandButton.SLOT_FORWARD,
        ),
        MediaButtonSpec(
          icon = Icon(CommandButton.ICON_PREVIOUS),
          command = prevChapterCommand,
          displayName = "Previous Chapter",
          slot = CommandButton.SLOT_OVERFLOW,
        ),
        MediaButtonSpec(
          icon = Icon(CommandButton.ICON_NEXT),
          command = nextChapterCommand,
          displayName = "Next Chapter",
          slot = CommandButton.SLOT_OVERFLOW,
        ),
        MediaButtonSpec(
          icon = if (speedConfirmation) speedIcon(mediaRepository.playbackSpeed.value) else Icon(CommandButton.ICON_PLAYBACK_SPEED),
          command = speedCommand,
          displayName = "Playback speed",
          slot = CommandButton.SLOT_OVERFLOW,
        ),
        MediaButtonSpec(
          icon = if (bookmarkConfirmation) Icon(CommandButton.ICON_CHECK_CIRCLE_UNFILLED) else Icon(CommandButton.ICON_BOOKMARK_UNFILLED),
          command = bookmarkCommand,
          displayName = "Create bookmark",
          slot = CommandButton.SLOT_OVERFLOW,
        ),
      ).map { it.toCommandButton() }
    }

    private fun MediaButtonSpec.toCommandButton(): CommandButton =
      when (icon) {
        is Icon.Media3 -> CommandButton.Builder(icon.id)
        is Icon.Res -> CommandButton.Builder(CommandButton.ICON_UNDEFINED).setCustomIconResId(icon.id)
      }.setSessionCommand(command)
        .setDisplayName(displayName)
        .setEnabled(true)
        .setSlots(slot)
        .build()

    internal fun grantCoverPermission(packageName: String) {
      context.grantUriPermission(
        packageName,
        "content://${BuildConfig.APPLICATION_ID}.cover/".toUri(),
        Intent.FLAG_GRANT_READ_URI_PERMISSION or
          Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
          Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
      )
    }

    override fun onConnect(
      session: MediaSession,
      controller: MediaSession.ControllerInfo,
    ): MediaSession.ConnectionResult {
      activeMediaControllers.onConnected(controller.packageName)
      grantCoverPermission(controller.packageName)

      val sessionCommands =
        MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
          .buildUpon()
          .add(prevChapterCommand)
          .add(rewindCommand)
          .add(forwardCommand)
          .add(nextChapterCommand)
          .add(speedCommand)
          .add(bookmarkCommand)
          .build()

      // every controller gets the full command set, as before media3 restricted untrusted controllers
      return MediaSession
        .ConnectionResult
        .AcceptedResultBuilder()
        .setAvailablePlayerCommands(MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
        .setAvailableSessionCommands(sessionCommands)
        .setMediaButtonPreferences(mediaButtons())
        .build()
    }

    override fun onDisconnected(
      session: MediaSession,
      controller: MediaSession.ControllerInfo,
    ) {
      activeMediaControllers.onDisconnected(controller.packageName)
      super.onDisconnected(session, controller)
    }

    override fun onCustomCommand(
      session: MediaSession,
      controller: MediaSession.ControllerInfo,
      customCommand: SessionCommand,
      args: Bundle,
    ): ListenableFuture<SessionResult> {
      Timber.d("Executing: ${customCommand.customAction}")

      return when (customCommand.customAction) {
        PREV_CHAPTER_COMMAND -> accepted { mediaRepository.previousTrack(rewindRequired = true) }
        REWIND_COMMAND -> accepted { mediaRepository.rewind() }
        FORWARD_COMMAND -> accepted { mediaRepository.forward() }
        NEXT_CHAPTER_COMMAND -> accepted { mediaRepository.nextTrack() }
        SPEED_COMMAND -> accepted { cyclePlaybackSpeed(session) }
        BOOKMARK_COMMAND -> accepted { createBookmark(session) }
        else -> super.onCustomCommand(session, controller, customCommand, args)
      }
    }

    private inline fun accepted(action: () -> Unit): ListenableFuture<SessionResult> {
      action()
      return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    /**
     * Creates a bookmark and shows a check mark on every controller for a moment. Presses during
     * the handling are ignored. Runs on the main dispatcher only, so [bookmarkFeedback] needs no
     * synchronization.
     */
    private fun createBookmark(session: MediaSession) {
      if (bookmarkFeedback?.isActive == true) {
        return
      }

      bookmarkFeedback =
        feedbackScope.launch(Dispatchers.Main) {
          createBookmarkOrNull()?.let { showBookmarkConfirmation(session) }
        }
    }

    private suspend fun createBookmarkOrNull(): Bookmark? =
      try {
        mediaRepository.createBookmark()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Timber.w(e, "Unable to create bookmark from the media session")
        null
      }

    private suspend fun showBookmarkConfirmation(session: MediaSession) {
      bookmarkConfirmation = true
      refreshMediaButtons(session)
      delay(BUTTON_FEEDBACK_DURATION)
      bookmarkConfirmation = false
      refreshMediaButtons(session)
    }

    override fun onGetLibraryRoot(
      session: MediaLibraryService.MediaLibrarySession,
      browser: MediaSession.ControllerInfo,
      params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<MediaItem>> = libraryTree.getRootItem()

    override fun onGetChildren(
      session: MediaLibraryService.MediaLibrarySession,
      browser: MediaSession.ControllerInfo,
      parentId: String,
      page: Int,
      pageSize: Int,
      params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = libraryTree.getChildren(parentId, page, pageSize, session)

    override fun onGetItem(
      session: MediaLibraryService.MediaLibrarySession,
      browser: MediaSession.ControllerInfo,
      mediaId: String,
    ): ListenableFuture<LibraryResult<MediaItem>> = libraryTree.getItem(mediaId)

    override fun onSetMediaItems(
      mediaSession: MediaSession,
      controller: MediaSession.ControllerInfo,
      mediaItems: List<MediaItem>,
      startIndex: Int,
      startPositionMs: Long,
    ): ListenableFuture<MediaItemsWithStartPosition> =
      mediaItems.singleOrNull()?.let { mediaItem ->
        if (MediaLibraryTree.isBookPath(mediaItem.mediaId) && startIndex == C.INDEX_UNSET && startPositionMs == C.TIME_UNSET) {
          futureScope
            .listenableFuture {
              val (bookId, libraryType) = MediaLibraryTree.parseBookPath(mediaItem.mediaId)
              lissenMediaProvider
                .fetchBook(bookId, libraryType)
                .foldAsync(
                  onSuccess = {
                    preferences.savePlayingItem(it)
                    registerPlayback(
                      book = it,
                      reconcileInBackground = !lissenMediaProvider.isForceCacheEnabled() && !lissenMediaProvider.isOffline(),
                    )
                    PlaybackService.bookToChapterMediaItems(it)
                  },
                  onFailure = { MediaItemsWithStartPosition(emptyList(), 0, 0) },
                )
            }
        } else {
          null
        }
      } ?: super.onSetMediaItems(mediaSession, controller, mediaItems, startIndex, startPositionMs)

    override fun onPlaybackResumption(
      mediaSession: MediaSession,
      controller: MediaSession.ControllerInfo,
      isForPlayback: Boolean,
    ): ListenableFuture<MediaItemsWithStartPosition> =
      futureScope
        .listenableFuture {
          Timber.d("Resuming playback for: $controller (isForPlayback=$isForPlayback)")

          // a failed resumption plays nothing and raises no player error, so whoever asked to play
          // (e.g. the widget) learns the outcome only from here
          try {
            resumptionQueue(isForPlayback)
              .also { if (isForPlayback) mediaRepository.onPlaybackResumptionFinished(succeeded = true) }
          } catch (e: Throwable) {
            if (isForPlayback) mediaRepository.onPlaybackResumptionFinished(succeeded = false)
            throw e
          }
        }

    private suspend fun resumptionQueue(isForPlayback: Boolean): MediaItemsWithStartPosition {
      val storedBook =
        preferences.getLastPlayingItem()
          ?: throw IllegalStateException("No last played book stored")

      val forceCache = lissenMediaProvider.isForceCacheEnabled()
      val offline = lissenMediaProvider.isOffline()
      val cachedBook = fetchCachedBookForResumption(storedBook)

      if (cachedBook != null || forceCache || offline || !isForPlayback) {
        val localBook = cachedBook ?: storedBookWithLatestProgress(storedBook)
        if (localBook.canProducePlaybackQueue().not()) {
          throw IllegalStateException("Book can't produce a playback queue (bookId=${localBook.id})")
        }
        if (isForPlayback) {
          cachedBook?.let { preferences.savePlayingItem(it) }
          registerPlayback(
            book = localBook,
            reconcileInBackground = !forceCache && !offline,
          )
        }
        return PlaybackService.bookToChapterMediaItems(localBook)
      }

      val refreshedBook = refreshBookForResumption(storedBook)
      val book = refreshedBook ?: storedBookWithLatestProgress(storedBook)

      if (book.canProducePlaybackQueue().not()) {
        throw IllegalStateException("Book can't produce a playback queue (bookId=${book.id})")
      }

      refreshedBook?.let { preferences.savePlayingItem(it) }
      registerPlayback(
        book = book,
        reconcileInBackground = refreshedBook == null,
      )

      return PlaybackService.bookToChapterMediaItems(book)
    }

    private suspend fun registerPlayback(
      book: DetailedItem,
      reconcileInBackground: Boolean = false,
    ) = withContext(Dispatchers.Main.immediate) {
      smartSleepTimerService.cancelPendingExpiry()
      ambientTailController.cancelWithoutRestore()
      playbackSynchronizationService.startPlaybackSynchronization(book)
      mediaRepository.registerPlayingBook(book)
      if (reconcileInBackground) {
        playbackSynchronizationService.requestBackgroundRefresh(refreshFinishedMark = true)
      }
    }

    private suspend fun fetchCachedBookForResumption(storedBook: DetailedItem): DetailedItem? =
      try {
        lissenMediaProvider
          .fetchCachedBookPrepared(storedBook.id)
          ?.takeIf { it.id == storedBook.id && it.canProducePlaybackQueue() }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Timber.w("Unable to read cached book for resumption (bookId=${storedBook.id}) due to: ${e.message}")
        null
      }

    /** The stored item is always playable as it was. A cache failure must not take that away. */
    private suspend fun storedBookWithLatestProgress(storedBook: DetailedItem): DetailedItem =
      try {
        lissenMediaProvider.withLatestProgress(storedBook)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Timber.w("Unable to read the latest local progress for resumption (bookId=${storedBook.id}) due to: ${e.message}")
        storedBook
      }

    private suspend fun refreshBookForResumption(storedBook: DetailedItem): DetailedItem? {
      val refreshed =
        try {
          withTimeoutOrNull(REFRESH_TIMEOUT) { lissenMediaProvider.fetchBook(storedBook.id, storedBook.libraryType) }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Timber.w("Unable to refresh last played book (bookId=${storedBook.id}) for resumption due to: ${e.message}")
          return null
        }

      return when (refreshed) {
        null -> {
          Timber.w("Timed out refreshing last played book (bookId=${storedBook.id}) for resumption")
          null
        }

        is OperationResult.Error -> {
          Timber.w(
            "Unable to refresh last played book (bookId=${storedBook.id}) for resumption due to: ${refreshed.message}",
          )
          null
        }

        is OperationResult.Success -> {
          refreshed
            .data
            .takeIf { it.canProducePlaybackQueue() }
            ?: run {
              Timber.w("Refreshed last played book (bookId=${storedBook.id}) can't produce a playback queue")
              null
            }
        }
      }
    }

    override fun onSearch(
      session: MediaLibraryService.MediaLibrarySession,
      browser: MediaSession.ControllerInfo,
      query: String,
      params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<Void>> {
      val searchFuture = searchFutureFor(query)

      searchFuture.addListener({
        val resultSetSize =
          try {
            searchFuture.get().size
          } catch (ex: Exception) {
            Timber.w("Unable to obtain search results for query '$query' due to: ${ex.message}")
            0
          }
        session.notifySearchResultChanged(browser, query, resultSetSize, params)
      }, context.mainExecutor)

      return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onGetSearchResult(
      session: MediaLibraryService.MediaLibrarySession,
      browser: MediaSession.ControllerInfo,
      query: String,
      page: Int,
      pageSize: Int,
      params: MediaLibraryService.LibraryParams?,
    ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
      val searchFuture = searchFutureFor(query)
      return Futures.transform(
        searchFuture,
        { items ->
          val fromIndex = (page * pageSize).coerceAtMost(items.size)
          val toIndex = (fromIndex + pageSize).coerceAtMost(items.size)
          LibraryResult.ofItemList(items.subList(fromIndex, toIndex), params)
        },
        context.mainExecutor,
      )
    }

    companion object {
      internal const val PREV_CHAPTER_COMMAND = "notification_prev_chapter"
      internal const val REWIND_COMMAND = "notification_rewind"
      internal const val FORWARD_COMMAND = "notification_forward"
      internal const val NEXT_CHAPTER_COMMAND = "notification_next_chapter"
      internal const val SPEED_COMMAND = "notification_playback_speed"
      internal const val BOOKMARK_COMMAND = "notification_bookmark"

      private val REFRESH_TIMEOUT = 2_000.milliseconds
      private val BUTTON_FEEDBACK_DURATION = 3_000.milliseconds
      private const val DOUBLE_TAP_PAUSE_WINDOW_MS = 600L
      private const val DEFERRED_RESCUE_COMMIT_MS = 700L

      sealed interface Icon {
        val id: Int

        @JvmInline
        value class Media3(
          override val id: Int,
        ) : Icon

        @JvmInline
        value class Res(
          override val id: Int,
        ) : Icon
      }

      fun Icon(value: Int): Icon = Icon.Media3(value)

      private val SPEED_ICONS =
        mapOf(
          1.0f to Icon(CommandButton.ICON_PLAYBACK_SPEED_1_0),
          1.2f to Icon(CommandButton.ICON_PLAYBACK_SPEED_1_2),
          1.5f to Icon(CommandButton.ICON_PLAYBACK_SPEED_1_5),
          2.0f to Icon(CommandButton.ICON_PLAYBACK_SPEED_2_0),
          3.0f to Icon.Res(R.drawable.ic_playback_speed_3_0),
        )

      private fun speedIcon(speed: Float) = SPEED_ICONS[speed] ?: Icon(CommandButton.ICON_PLAYBACK_SPEED)

      private val SKIP_BACK_ICONS =
        mapOf(
          5 to Icon(CommandButton.ICON_SKIP_BACK_5),
          10 to Icon(CommandButton.ICON_SKIP_BACK_10),
          15 to Icon(CommandButton.ICON_SKIP_BACK_15),
          30 to Icon(CommandButton.ICON_SKIP_BACK_30),
        )

      private val SKIP_FORWARD_ICONS =
        mapOf(
          5 to Icon(CommandButton.ICON_SKIP_FORWARD_5),
          10 to Icon(CommandButton.ICON_SKIP_FORWARD_10),
          15 to Icon(CommandButton.ICON_SKIP_FORWARD_15),
          30 to Icon(CommandButton.ICON_SKIP_FORWARD_30),
        )
    }
  }

@Suppress("DEPRECATION")
private inline fun <reified T : Parcelable> Intent.getParcelable(key: String): T? =
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    getParcelableExtra(key, T::class.java)
  } else {
    getParcelableExtra(key)
  }
