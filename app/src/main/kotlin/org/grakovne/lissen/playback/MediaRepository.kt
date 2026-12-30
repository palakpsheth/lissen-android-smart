package org.grakovne.lissen.playback

import androidx.annotation.VisibleForTesting
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.EpisodeOrderingConfiguration
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.ordering.ReorderPlanner
import org.grakovne.lissen.domain.Bookmark
import org.grakovne.lissen.domain.ChaptersTimerOption
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DetailedItem.Companion.same
import org.grakovne.lissen.domain.DurationTimerOption
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.autoskip.AutoSkipPreferences
import org.grakovne.lissen.playback.autoskip.PlaybackSteps
import org.grakovne.lissen.playback.service.DefaultTimerActivator
import org.grakovne.lissen.playback.service.calculateChapterIndex
import org.grakovne.lissen.playback.smart.AMBIENT_MEDIA_ID_PREFIX
import org.grakovne.lissen.playback.smart.AmbientTailController
import org.grakovne.lissen.playback.smart.SmartSleepTelemetryRecorder
import org.grakovne.lissen.playback.smart.SmartSleepTimerService
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@UnstableApi
@Singleton
class MediaRepository
  @Inject
  constructor(
    private val preferences: PlaybackPreferences,
    private val autoSkipPreferences: AutoSkipPreferences,
    private val mediaChannel: LissenMediaProvider,
    private val eventBus: PlaybackEventBus,
    private val defaultTimerActivator: DefaultTimerActivator,
    private val player: PlayerConnection,
    private val mainThread: MainThread,
    private val steps: PlaybackSteps,
    private val smartSleepTimerService: SmartSleepTimerService,
    private val smartSleepTelemetryRecorder: SmartSleepTelemetryRecorder,
    private val ambientTailController: AmbientTailController,
  ) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var defaultTimerRetryJob: Job? = null

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _timerOption = MutableStateFlow<TimerOption?>(null)
    val timerOption: StateFlow<TimerOption?> = _timerOption.asStateFlow()

    // the chapter a chapters timer must reach, by id; re-arms keep it, while a fresh choice,
    // an explicit chapter pick, or a book reorder moves it
    private var timerTargetChapterId: String? = null
    private var retargetChaptersTimer = false

    private val _timerRemaining = MutableStateFlow<Long?>(null)
    val timerRemaining: StateFlow<Long?> = _timerRemaining.asStateFlow()

    private var playWhenReady = false

    private data class DeferredTimer(
      val bookId: String?,
      val option: TimerOption,
    )

    private var deferredTimer: DeferredTimer? = null
    private val _isPlaybackReady = MutableStateFlow(false)
    val isPlaybackReady: StateFlow<Boolean> = _isPlaybackReady.asStateFlow()

    private val _totalPosition = MutableStateFlow(0.0)
    val totalPosition: StateFlow<Double> = _totalPosition.asStateFlow()

    private val _playingBook = MutableStateFlow<DetailedItem?>(null)
    val playingBook: StateFlow<DetailedItem?> = _playingBook.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val markedFinished: Flow<Boolean> =
      playingBook
        .map { it?.id }
        .distinctUntilChanged()
        .flatMapLatest { id -> id?.let { mediaChannel.finishedFlow(it) } ?: flowOf(false) }

    private val _finishedBook = MutableStateFlow<DetailedItem?>(null)
    val finishedBook: StateFlow<DetailedItem?> = _finishedBook.asStateFlow()

    private val _playbackResumptions = MutableSharedFlow<Boolean>(extraBufferCapacity = 1)

    /**
     * One value per finished session playback resumption: true when it produced a queue to play,
     * false when it failed. A failed resumption plays nothing and raises no player error.
     */
    val playbackResumptions: SharedFlow<Boolean> = _playbackResumptions.asSharedFlow()

    private val _mediaPreparingError = MutableStateFlow(false)
    val mediaPreparingError: StateFlow<Boolean> = _mediaPreparingError.asStateFlow()

    private val _playbackSpeed = MutableStateFlow(preferences.getPlaybackSpeed())
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

    private val _currentChapterIndex = MutableStateFlow(0)
    val currentChapterIndex: StateFlow<Int> = _currentChapterIndex.asStateFlow()

    private val _currentChapterPosition = MutableStateFlow(0.0)
    val currentChapterPosition: StateFlow<Double> = _currentChapterPosition.asStateFlow()

    private val _currentChapterDuration = MutableStateFlow(0.0)
    val currentChapterDuration: StateFlow<Double> = _currentChapterDuration.asStateFlow()

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    private val playingBookmarks by lazy { PlayingBookmarks(mediaChannel, playingBook, scope, ioDispatcher) }
    val bookmarks: StateFlow<List<Bookmark>> get() = playingBookmarks.bookmarks

    @Volatile
    private var queueRebuildInFlight = false

    @Volatile
    private var queueBuildingItemId: String? = null

    private var suppressedByAmbientTail = false
    private var suppressingAmbientReconcile = false

    private val progressPoller =
      ProgressPoller(
        intervalMs = PROGRESS_UPDATE_INTERVAL_MS,
        schedule = mainThread::postDelayed,
        cancel = mainThread::cancel,
        onTick = { updateProgressWhenReady() },
      )

    private fun syncPlayingState(isPlaying: Boolean) {
      _isPlaying.value = isPlaying

      when (isPlaying) {
        true -> {
          progressPoller.start()
          reconcileDefaultTimer()
        }

        false -> {
          cancelDefaultTimerRetry()
          progressPoller.stop()
          updateProgressWhenReady()
        }
      }
    }

    private val playerListener =
      object : PlayerConnection.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
          if (isAmbientTailActive()) {
            suppressedByAmbientTail = true
            return
          }
          suppressedByAmbientTail = false
          syncPlayingState(isPlaying)
        }

        override fun onMediaItemTransition() {
          if (!suppressedByAmbientTail || isAmbientTailActive()) return
          suppressedByAmbientTail = false
          val playing = player.isPlaying
          syncPlayingState(playing)
          if (!playing) reconcileDefaultTimer()
        }

        override fun onPositionDiscontinuity(byPlayback: Boolean) {
          if (queueRebuildInFlight || isAmbientTailActive()) return

          updateProgressWhenReady()

          when (byPlayback) {
            true -> {
              if (!retargetChaptersTimer) shrinkChaptersOption(totalPosition.value)
            }

            false -> {
              adjustTimer(totalPosition.value, retarget = retargetChaptersTimer)
              retargetChaptersTimer = false
            }
          }
        }

        override fun onEnded() {
          if (isAmbientTailActive()) return
          _finishedBook.value = _playingBook.value
          player.seekTo(0, 0)
          player.pause()
        }

        override fun onError(error: PlaybackException) {
          Timber.e(error, "Playback error: ${error.errorCodeName}")
          cancelDefaultTimerRetry()
          queueRebuildInFlight = false
          progressPoller.stop()
          _isPlaying.value = false
          playWhenReady = false
          queueBuildingItemId = null
          _mediaPreparingError.value = true
        }
      }

    init {
      player.connect(playerListener) {
        scope.launch { eventBus.events.collect(::onPlaybackEvent) }
        scope.launch {
          eventBus.smartSleepProjection.collect(::onSmartSleepProjection)
        }
        // a default chosen in settings applies to playback already in progress
        scope.launch {
          preferences.defaultTimerOptionFlow.collect { reconcileDefaultTimer() }
        }
        scope.launch {
          var wasAmbient = false
          ambientTailController.isAmbientTailPlaying.collect { active ->
            if (active) {
              suppressedByAmbientTail = true
              cancelDefaultTimerRetry()
              progressPoller.stop()
              _isPlaying.value = false
            } else if (wasAmbient) {
              if (suppressingAmbientReconcile) {
                if (!isAmbientTailActive()) suppressedByAmbientTail = false
              } else if (!isAmbientTailActive()) {
                val wasSuppressed = suppressedByAmbientTail
                suppressedByAmbientTail = false
                val playing = if (wasSuppressed) player.isPlaying.also(::syncPlayingState) else _isPlaying.value
                if (!playing) reconcileDefaultTimer()
              }
            }
            wasAmbient = active
          }
        }
        scope.launch {
          var wasExpiryPending = false
          smartSleepTimerService.isExpiryPending.collect { pending ->
            if (wasExpiryPending && !pending && !isAmbientTailActive()) {
              reconcileDefaultTimer()
            }
            wasExpiryPending = pending
          }
        }
        // MediaController does not replay onIsPlayingChanged for playback that is already
        // running when the controller connects, so seed the state and try to arm once.
        scope.launch {
          playerListener.onIsPlayingChanged(player.isPlaying)
        }
      }
    }

    private fun onSmartSleepProjection(projection: SmartSleepProjectionState) {
      if (_timerOption.value != SmartTimerOption) return
      when {
        projection.phase == SmartSleepPhase.CANARY_FADING -> Unit
        projection.projectedRemainingSeconds != null -> _timerRemaining.value = projection.projectedRemainingSeconds
        projection.phase == SmartSleepPhase.HANDHELD_ACTIVE -> Unit
        else -> _timerRemaining.value = null
      }
    }

    private fun onPlaybackEvent(event: PlaybackEvent) {
      when (event) {
        is PlaybackEvent.PlaybackReady -> {
          onPlaybackReady(event.bookId)
        }

        is PlaybackEvent.TimerExpired -> {
          val wasSmart = _timerOption.value == SmartTimerOption
          Timber.d(
            "TimerExpired received: wasSmart=$wasSmart, ambientActive=${isAmbientTailActive()}, expiryPending=${smartSleepTimerService.isExpiryPending.value}",
          )
          defaultTimerActivator.onTimerExpired()
          timerTargetChapterId = null
          retargetChaptersTimer = false
          _timerOption.value = null
          _timerRemaining.value = null
          if (!wasSmart && !ambientTailController.isAmbientTailPlaying.value) {
            pause()
          }
          if (wasSmart && !smartSleepTimerService.isActive && !smartSleepTimerService.isExpiryPending.value && !isAmbientTailActive()) {
            reconcileDefaultTimer()
          }
        }

        is PlaybackEvent.TimerCancelled -> {}

        is PlaybackEvent.TimerTick -> {
          _timerRemaining.value = event.remainingSeconds
        }
      }
    }

    private fun onPlaybackReady(bookId: String) {
      if (queueBuildingItemId == bookId) queueBuildingItemId = null
      val book = _playingBook.value?.takeIf { it.id == bookId } ?: return

      val rebuilt = queueRebuildInFlight
      queueRebuildInFlight = false

      if (rebuilt.not()) updateProgress(book)
      completePlaybackPreparation()
      reconcileDefaultTimer()
    }

    private fun completePlaybackPreparation() {
      if (player.isPlaying && !isAmbientTailActive()) progressPoller.start()

      _isPlaybackReady.value = true

      val shouldPlay = playWhenReady
      playWhenReady = false
      if (shouldPlay) {
        mainThread.run {
          if (isAmbientTailActive()) {
            ambientTailController.stopAndRestorePausedBook(earlyStop = true)
          }
          play()
        }
      }
    }

    fun updateTimer(
      timerOption: TimerOption?,
      position: Double? = null,
    ) {
      mainThread.run {
        if (isAmbientTailActive()) {
          suppressingAmbientReconcile = true
          try {
            ambientTailController.stopAndRestorePausedBook(earlyStop = true)
          } finally {
            suppressingAmbientReconcile = false
          }
        }
        defaultTimerActivator.onTimerManuallySet(timerOption)
        playingBook.value?.id?.let { preferences.savePerBookTimerOption(it, timerOption) }
        cancelDefaultTimerRetry()

        val applied = applyTimer(timerOption, position, activationSource = TimerActivationSource.MANUAL)
        deferredTimer = timerOption.takeIf { !applied }?.let { DeferredTimer(playingBook.value?.id, it) }
        if (!applied) scheduleDefaultTimerRetry()
      }
    }

    private fun applyTimer(
      timerOption: TimerOption?,
      position: Double? = null,
      activationSource: TimerActivationSource = TimerActivationSource.MANUAL,
    ): Boolean {
      val previous = _timerOption.value

      val applied: TimerOption? =
        when (timerOption) {
          is DurationTimerOption -> {
            timerTargetChapterId = null
            scheduleServiceTimer(timerOption.duration * 60.0, timerOption)
            timerOption
          }

          is ChaptersTimerOption -> {
            val book = playingBook.value ?: return false
            val currentPosition = position ?: totalPosition.value
            val effective = effectiveChapters(book, currentPosition, timerOption.chapters)
            val effectiveOption = ChaptersTimerOption(effective)
            val delay =
              PlaybackGeometry
                .remainingInChapters(
                  book = book,
                  totalPosition = currentPosition,
                  chapters = effective,
                  speed = preferences.getPlaybackSpeed(),
                  autoSkip = autoSkipPreferences.get(book.id),
                ) ?: return false

            timerTargetChapterId = targetChapterId(book, currentPosition, effective)
            // a zero delay is valid (seeking into the outro): the timer expires at once
            scheduleServiceTimer(delay.coerceAtLeast(0.0), effectiveOption)
            effectiveOption
          }

          SmartTimerOption -> {
            timerTargetChapterId = null
            eventBus.send(PlaybackCommand.StartSmartTimer(activationSource))
            SmartTimerOption
          }

          null -> {
            timerTargetChapterId = null
            if (previous != SmartTimerOption) {
              cancelServiceTimer()
            }
            null
          }
        }

      retargetChaptersTimer = false
      _timerOption.value = applied

      if (previous == SmartTimerOption && applied != SmartTimerOption) {
        eventBus.send(PlaybackCommand.StopSmartTimer)
        _timerRemaining.value = null
      }

      when (applied) {
        SmartTimerOption -> {
          onSmartSleepProjection(eventBus.smartSleepProjection.value)
        }

        null -> {
          _timerRemaining.value = null
        }

        else -> {}
      }

      return true
    }

    fun stopAmbientTail() {
      eventBus.send(PlaybackCommand.AmbientTailStopRequested)
    }

    fun rewind() {
      seekTo(totalPosition.value - getSeekTime(preferences.getSeekTime().rewind))
    }

    fun forward() {
      seekTo(totalPosition.value + getSeekTime(preferences.getSeekTime().forward), step = true)
    }

    fun setChapter(index: Int) {
      val book = playingBook.value ?: return
      val chapter = book.chapters.getOrNull(index)

      when (chapter) {
        null -> Timber.w("Unable to set chapter index=$index for ${book.id}: no such chapter")
        else -> seekTo(chapter.start, retarget = true)
      }
    }

    fun clearPlayingBook() {
      val bookId = _playingBook.value?.id
      Timber.d("Clearing playing book: $bookId")

      _isPlaying.value = false
      _playingBook.value = null
      _finishedBook.value = null
      clearPreparedItem()
      progressPoller.stop()
      mainThread.run {
        smartSleepTimerService.cancelPendingExpiry()
        ambientTailController.cancelWithoutRestore()
        player.clear()
      }
      preferences.clearPlayingItem(bookId)
    }

    fun clearFinishedBook() {
      _finishedBook.value = null
    }

    fun restartFromBeginning(isFinished: Boolean) {
      mainThread.run {
        val book = _playingBook.value ?: return@run
        Timber.d("Restarting ${book.id} from the beginning (isFinished=$isFinished)")

        cancelDefaultTimerRetry()
        smartSleepTimerService.cancelPendingExpiry()
        if (isAmbientTailActive()) {
          suppressingAmbientReconcile = true
          try {
            ambientTailController.stopAndRestorePausedBook(earlyStop = true)
          } finally {
            suppressingAmbientReconcile = false
          }
        }
        clearActiveTimer()
        _timerRemaining.value = null
        deferredTimer = deferredTimer?.takeIf { it.bookId == null }
        playWhenReady = false
        _isPlaying.value = false
        progressPoller.stop()

        player.pause()
        player.whenConnected { player.seekTo(0, 0L) }

        val updatedBook =
          book.copy(
            progress =
              MediaProgress(
                currentTime = 0.0,
                isFinished = isFinished,
                lastUpdate = System.currentTimeMillis(),
              ),
          )
        _totalPosition.value = 0.0
        _currentChapterIndex.value = 0
        _currentChapterPosition.value = 0.0
        _currentChapterDuration.value =
          book.chapters.firstOrNull()?.duration ?: book.files.firstOrNull()?.duration ?: 0.0
        _finishedBook.value = null
        _playingBook.value = updatedBook
        preferences.savePlayingItem(updatedBook)
      }
    }

    fun onBookOpened(bookId: String) {
      mainThread.run {
        if (_playingBook.value?.id == bookId && !_isPlaying.value && !isAmbientTailActive()) {
          Timber.d("Resetting timer eligibility on paused book reopen: bookId=$bookId")
          defaultTimerActivator.onNewBookPrepared()
          reconcileDefaultTimer()
        }
      }
    }

    fun setTotalPosition(totalPosition: Double) {
      seekTo(totalPosition)
    }

    fun setChapterPosition(chapterPosition: Double) {
      val book = playingBook.value ?: return

      PlaybackGeometry
        .absolutePosition(book, totalPosition.value, chapterPosition)
        ?.let { seekTo(it) }
        ?: Timber.w("Unable to set chapter position=${chapterPosition.toInt()}s for ${book.id}: no current chapter")
    }

    fun prepareAndPlay(book: DetailedItem) {
      Timber.d("prepareAndPlay: bookId=${book.id}, alreadyReady=${isPlaybackReady.value}")

      if (isPlaybackReady.value && _playingBook.value?.same(book) == true) {
        mainThread.run {
          if (isAmbientTailActive()) {
            ambientTailController.stopAndRestorePausedBook(earlyStop = true)
          }
          play()
        }
      } else {
        if (isPlaybackReady.value && _playingBook.value?.same(book) != true) {
          clearPreparedItem()
        }
        playWhenReady = true
        startPreparingPlayback(book)
      }
    }

    fun togglePlayPause() {
      if (isAmbientTailActive()) {
        stopAmbientTail()
        return
      }
      if (currentChapterIndex.value == -1) {
        Timber.w("Tried to toggle play/pause in the empty book. Skipping")
        return
      }

      when (isPlaying.value) {
        true -> pause()
        false -> play()
      }
    }

    /**
     * Sends a play request to the session even when no book is loaded here. On an empty player the
     * session resumes the last played book itself (MediaLibrarySessionCallback.onPlaybackResumption),
     * the same way it does for a headset or Bluetooth play button.
     */
    fun requestSessionPlayback() = play()

    /** Called by the session when a playback resumption has produced a queue or failed. */
    fun onPlaybackResumptionFinished(succeeded: Boolean) {
      _playbackResumptions.tryEmit(succeeded)
    }

    fun setPlaybackSpeed(factor: Float) {
      Timber.d("Setting playback speed to $factor")
      val speed = PlaybackGeometry.clampPlaybackSpeed(factor)

      player.setPlaybackSpeed(speed)
      _playbackSpeed.value = speed
      preferences.savePlaybackSpeed(speed)

      smartSleepTimerService.onUserInteraction()
      adjustTimer(totalPosition.value)
    }

    private data class PreparedBookCandidate(
      val book: DetailedItem,
      val reconcileInBackground: Boolean,
    )

    suspend fun preparePlayback(
      bookId: String,
      libraryType: LibraryType? = null,
      chapterId: String? = null,
    ): Boolean {
      val candidateResult: OperationResult<PreparedBookCandidate> =
        withContext(ioDispatcher) {
          val forceCache = mediaChannel.isForceCacheEnabled()
          val offline = mediaChannel.isOffline()
          val cached =
            if (!forceCache && !offline && libraryType == LibraryType.PODCAST) {
              null
            } else {
              mediaChannel
                .fetchCachedBookPrepared(bookId)
                ?.takeIf { it.id == bookId }
                ?.takeIf { forceCache || offline || isStoredAudiobookCandidate(it, libraryType) }
            }
          if (cached != null) {
            OperationResult.Success(
              PreparedBookCandidate(
                book = cached,
                reconcileInBackground = !forceCache,
              ),
            )
          } else {
            val stored =
              if (!forceCache) {
                preferences
                  .getLastPlayingItem()
                  ?.takeIf { it.id == bookId && it.canProducePlaybackQueue() }
                  ?.takeIf { isStoredAudiobookCandidate(it, libraryType) }
              } else {
                null
              }

            if (stored != null) {
              val normalized =
                stored.copy(
                  localProvided = false,
                  chapters = stored.chapters.map { chapter -> chapter.copy(available = true) },
                )
              val withProgress = mediaChannel.withLatestProgress(normalized)
              OperationResult.Success(
                PreparedBookCandidate(
                  book = withProgress,
                  reconcileInBackground = true,
                ),
              )
            } else {
              mediaChannel
                .fetchBook(bookId, libraryType)
                .map { fetched ->
                  PreparedBookCandidate(
                    book = fetched,
                    reconcileInBackground = !forceCache && fetched.localProvided,
                  )
                }
            }
          }
        }

      return withContext(Dispatchers.Main.immediate) {
        candidateResult.fold(
          onSuccess = { candidate ->
            val targetBook = chapterId?.let { id -> candidate.book.openedAt(id) } ?: candidate.book
            startPreparingPlayback(
              book = targetBook,
              reconcileInBackground = candidate.reconcileInBackground,
              suppressBackgroundSeek = chapterId != null,
              refreshSameBookInBackground = !mediaChannel.isForceCacheEnabled(),
            )
            playingBookmarks.refreshFromServerAsync()
            if (!mediaChannel.isForceCacheEnabled()) {
              scope.launch { updateFinished() }
            }
            true
          },
          onFailure = {
            _mediaPreparingError.value = true
            false
          },
        )
      }
    }

    private fun isStoredAudiobookCandidate(
      stored: DetailedItem,
      requestedType: LibraryType?,
    ): Boolean {
      val effectiveType = requestedType ?: stored.libraryType
      if (effectiveType == LibraryType.PODCAST) return false
      if (effectiveType == LibraryType.LIBRARY) return true
      return !mediaChannel.isPodcastLibrary(stored.libraryId, null)
    }

    private fun DetailedItem.openedAt(chapterId: String): DetailedItem {
      val chapter = chapters.firstOrNull { it.id == chapterId } ?: return this

      return copy(
        progress =
          MediaProgress(
            currentTime = chapter.start,
            isFinished = false,
            lastUpdate = progress?.lastUpdate ?: 0L,
          ),
      )
    }

    fun canReorderPlayingItem(itemId: String): Boolean =
      ReorderPlanner.canReorder(
        book = playingBook.value,
        itemId = itemId,
        playbackReady = isPlaybackReady.value,
      )

    fun reorderPlayingItem(
      itemId: String,
      configuration: EpisodeOrderingConfiguration?,
    ): Boolean {
      val book = playingBook.value ?: return false

      if (canReorderPlayingItem(itemId).not()) {
        Timber.w("Ignoring reorder of ${book.id}: not reorderable right now (ready=${isPlaybackReady.value})")
        return false
      }

      val wasPlaying = isPlaying.value
      val plan =
        ReorderPlanner.plan(
          book = book,
          configuration = configuration,
          totalPosition = totalPosition.value,
          now = System.currentTimeMillis(),
        ) ?: return true

      Timber.d("Reordering playing item ${book.id} to $configuration at ${plan.item.progress?.currentTime} (wasPlaying=$wasPlaying)")

      pause()
      _mediaPreparingError.value = false
      _isPlaybackReady.value = false

      playWhenReady = wasPlaying
      startPreparingPlayback(plan.item, keepActiveTimer = true)
      playingBookmarks.followReorder(from = book, to = plan.item)

      queueRebuildInFlight = true

      plan.item.progress?.let { _totalPosition.value = it.currentTime }
      updateCurrentTrackData()

      // the chapters are in a new order now, so a chapters timer is counted again from here
      if (_timerOption.value is ChaptersTimerOption) {
        adjustTimer(totalPosition.value, retarget = true)
      }

      return true
    }

    fun nextTrack() {
      val book = playingBook.value ?: return
      val next = PlaybackGeometry.nextChapter(book, totalPosition.value)
      Timber.d("Next track: bookId=${book.id}, currentChapter=${next - 1} -> $next")

      setChapter(next)
    }

    fun previousTrack(rewindRequired: Boolean = true) {
      val book = playingBook.value ?: return
      val position = totalPosition.value
      Timber.d("Previous track: bookId=${book.id}, position=${position.toInt()}s, rewind=$rewindRequired")

      PlaybackGeometry.previousChapter(book, position, rewindRequired)?.let { setChapter(it) }
    }

    fun clearPreparedItem() {
      resetPreparedState(sendCancelCommand = true)
    }

    fun onServiceDestroyed() {
      mainThread.run {
        progressPoller.stop()
        suppressedByAmbientTail = false
        _isPlaying.value = false
        queueBuildingItemId = null
        resetPreparedState(sendCancelCommand = false)
      }
    }

    private fun resetPreparedState(sendCancelCommand: Boolean) {
      cancelDefaultTimerRetry()
      if (sendCancelCommand) {
        clearActiveTimer()
      } else {
        timerTargetChapterId = null
        retargetChaptersTimer = false
        _timerOption.value = null
        _timerRemaining.value = null
      }
      // a choice made before any book existed still applies to the next one
      deferredTimer = deferredTimer?.takeIf { it.bookId == null }

      defaultTimerActivator.onNewBookPrepared()
      _mediaPreparingError.value = false
      playWhenReady = false
      _isPlaybackReady.value = false
      queueRebuildInFlight = false
    }

    private fun clearActiveTimer() {
      timerTargetChapterId = null
      retargetChaptersTimer = false
      val active = _timerOption.value ?: return
      _timerOption.value = null
      _timerRemaining.value = null
      if (active == SmartTimerOption) {
        eventBus.send(PlaybackCommand.StopSmartTimer)
      } else {
        cancelServiceTimer()
      }
    }

    fun applyBackgroundReconciledBook(book: DetailedItem) {
      mainThread.run {
        val current = _playingBook.value ?: return@run
        if (current.id != book.id || _isPlaying.value || playWhenReady || isAmbientTailActive()) return@run
        _playingBook.value = book
        preferences.savePlayingItem(book)
        queueRebuildInFlight = true
        queueBuildingItemId = book.id
        book.progress?.let { _totalPosition.value = it.currentTime }
        updateCurrentTrackData()
        eventBus.send(
          PlaybackCommand.PreparePlayback(
            book = book,
            reconcileInBackground = false,
            suppressBackgroundSeek = true,
          ),
        )
        if (_timerOption.value is ChaptersTimerOption) {
          adjustTimer(
            position = totalPosition.value,
            retarget = current.chapters.map { it.id } != book.chapters.map { it.id },
          )
        }
      }
    }

    fun registerPlayingBook(book: DetailedItem) {
      val current = _playingBook.value
      val sameBook = current?.same(book) ?: false

      if (sameBook.not() && queueRebuildInFlight && current?.id == book.id) {
        Timber.w("Ignoring registration of ${book.id} in another order: a rebuild is in flight")
        return
      }

      if (sameBook.not()) {
        Timber.d("Registering playing book prepared via media session: ${book.id}")

        if (current?.id != book.id) {
          _timerRemaining.value = null
          clearActiveTimer()
          deferredTimer = deferredTimer?.takeIf { it.bookId == null }
          defaultTimerActivator.onNewBookPrepared()
        } else if (!_isPlaying.value && !isAmbientTailActive()) {
          defaultTimerActivator.onNewBookPrepared()
        }
        _totalPosition.value = book.progress?.currentTime ?: 0.0
        _playingBook.value = book

        queueRebuildInFlight = false
        queueBuildingItemId = null
        _isPlaybackReady.value = true
        playingBookmarks.refreshFromServerAsync()
        if (!mediaChannel.isForceCacheEnabled()) {
          scope.launch { updateFinished() }
        }

        // a re-registration of the same book in a new order invalidates the timer's target
        if (current?.id == book.id &&
          _timerOption.value is ChaptersTimerOption &&
          current.chapters.map { it.id } != book.chapters.map { it.id }
        ) {
          adjustTimer(totalPosition.value, retarget = true)
        }
        reconcileDefaultTimer()
      } else if (!queueRebuildInFlight && !isAmbientTailActive() && (!_isPlaying.value || !_isPlaybackReady.value)) {
        val wasReady = _isPlaybackReady.value
        _isPlaybackReady.value = true
        if (!_isPlaying.value) {
          Timber.d("Resetting timer eligibility on paused session registration: bookId=${book.id}")
          defaultTimerActivator.onNewBookPrepared()
        }
        if (!_isPlaying.value || !wasReady) {
          reconcileDefaultTimer()
        }
      }
    }

    suspend fun createBookmark(title: String? = null): Bookmark? =
      withContext(Dispatchers.Main.immediate) {
        val book = _playingBook.value ?: return@withContext null
        playingBookmarks.create(book, _totalPosition.value, title)
      }

    suspend fun dropBookmark(bookmark: Bookmark) = playingBookmarks.drop(bookmark)

    suspend fun updateBookmarks() = playingBookmarks.refreshFromServer()

    suspend fun setFinished(finished: Boolean) {
      val book = _playingBook.value ?: return
      mediaChannel.setFinished(book, finished, _totalPosition.value)
    }

    suspend fun updateFinished() {
      val book = _playingBook.value ?: return
      withContext(ioDispatcher) { mediaChannel.updateFinished(book) }
    }

    @VisibleForTesting
    fun release() {
      cancelDefaultTimerRetry()
      progressPoller.stop()
      player.release()
      scope.cancel()
    }

    private fun scheduleServiceTimer(
      delay: Double,
      option: TimerOption,
    ) {
      eventBus.send(PlaybackCommand.SetTimer(delay, option))
    }

    private fun cancelServiceTimer() {
      eventBus.send(PlaybackCommand.CancelTimer)
    }

    private fun startPreparingPlayback(
      book: DetailedItem,
      keepActiveTimer: Boolean = false,
      reconcileInBackground: Boolean = false,
      suppressBackgroundSeek: Boolean = false,
      refreshSameBookInBackground: Boolean = false,
    ) {
      _finishedBook.value = null

      val sameBook = _playingBook.value?.same(book) ?: false
      queueRebuildInFlight = false

      when (sameBook) {
        true -> {
          if (queueBuildingItemId != book.id) completePlaybackPreparation()
          if ((reconcileInBackground || refreshSameBookInBackground) && !mediaChannel.isForceCacheEnabled()) {
            eventBus.send(
              PlaybackCommand.PreparePlayback(
                book = book,
                reconcileInBackground = true,
                suppressBackgroundSeek = suppressBackgroundSeek,
                refreshOnly = true,
              ),
            )
          }
        }

        false -> {
          cancelDefaultTimerRetry()
          if (!keepActiveTimer) clearActiveTimer()
          deferredTimer = deferredTimer?.takeIf { it.bookId == null }
          defaultTimerActivator.onNewBookPrepared()

          _totalPosition.value = 0.0
          _isPlaying.value = false

          _playingBook.value = book
          preferences.savePlayingItem(book)

          queueBuildingItemId = book.id
          eventBus.send(
            PlaybackCommand.PreparePlayback(
              book = book,
              reconcileInBackground = reconcileInBackground,
              suppressBackgroundSeek = suppressBackgroundSeek,
            ),
          )
        }
      }
    }

    private fun updateProgressWhenReady() {
      if (queueRebuildInFlight) return
      _playingBook.value?.let { updateProgress(it) }
    }

    private fun updateProgress(book: DetailedItem) {
      if (player.isConnected.not() || isAmbientTailActive()) return

      _totalPosition.value =
        PlaybackGeometry.totalPosition(
          book = book,
          mediaItemIndex = player.currentMediaItemIndex,
          filePosition = player.currentPositionMs / 1000.0,
          chapterStart = player.currentMediaItemChapterStartMs?.div(1000.0),
        )

      updateCurrentTrackData()
    }

    private fun updateCurrentTrackData() {
      val book = playingBook.value ?: return
      val progress = PlaybackGeometry.chapterProgress(book, totalPosition.value)

      _currentChapterIndex.value = progress.index
      _currentChapterPosition.value = progress.position
      _currentChapterDuration.value = progress.duration
    }

    private fun play() {
      mainThread.run { player.whenConnected { player.play(preferences.getPlaybackSpeed()) } }
    }

    private fun pause() {
      mainThread.run { player.pause() }
    }

    private fun seekTo(
      position: Double,
      step: Boolean = false,
      retarget: Boolean = false,
    ) {
      if (isAmbientTailActive()) {
        Timber.w("Ignoring seek to ${position.toInt()}s: the ambient tail owns the player")
        return
      }
      val book = playingBook.value ?: return

      if (queueRebuildInFlight) {
        Timber.d("Ignoring seek to ${position.toInt()}s: the queue is being rebuilt")
        return
      }

      val previousPosition = totalPosition.value
      val target = PlaybackGeometry.resolveSeek(book, from = previousPosition, to = position)
      if (target == null) {
        Timber.d("Tried to seek on the empty book")
        return
      }
      target.redirectedFrom?.let { from ->
        Timber.w("Seek to ${position.toInt()}s redirected from chapter $from to ${target.chapterIndex}: the target is not on the device")
      }

      // set only once the seek is accepted, so a refused seek cannot poison the next one
      if (retarget && _timerOption.value is ChaptersTimerOption) retargetChaptersTimer = true
      mainThread.run {
        if (step) steps.expect(target.chapterIndex, target.chapterPositionMs)
        player.seekTo(target.chapterIndex, target.chapterPositionMs)
        updateProgressWhenReady()
        smartSleepTimerService.onUserInteraction(SmartSleepEventType.MANUAL_SEEK)
      }

      smartSleepTelemetryRecorder.recordManualSeek(
        bookId = book.id,
        fromSeconds = previousPosition,
        toSeconds = target.totalPosition,
      )
    }

    /**
     * Arms the sleep timer from the current state: the deferred manual choice first, then the
     * per-book/app default. Returns true when a timer was actually scheduled.
     */
    private fun armDefaultTimerOnce(): Boolean {
      if (_timerOption.value != null) return false
      if (!_isPlaying.value && !_isPlaybackReady.value) {
        Timber.d("Skipping default timer arm: playback not ready")
        return false
      }
      if (isAmbientTailActive()) {
        Timber.d("Skipping default timer arm: ambient tail active")
        return false
      }
      if (smartSleepTimerService.isExpiryPending.value) {
        Timber.d("Skipping default timer arm: smart expiry pending")
        return false
      }
      // without a registered book we cannot tell the per-book option from the default
      val bookId = playingBook.value?.id ?: return false

      if (!defaultTimerActivator.isEligible()) {
        Timber.d("Skipping default timer arm: explicitly cancelled for current session (bookId=$bookId)")
        return false
      }

      deferredTimer?.let { deferred ->
        when (deferred.bookId == null || deferred.bookId == bookId) {
          false -> {
            deferredTimer = null
          }

          true -> {
            if (deferred.option != SmartTimerOption && !_isPlaying.value) {
              return false
            }
            if (!applyTimer(deferred.option, activationSource = TimerActivationSource.MANUAL)) return false
            deferredTimer = null
            return true
          }
        }
      }

      if (!_isPlaying.value && preferences.getEffectiveTimerOption(bookId) != SmartTimerOption) {
        return false
      }

      return defaultTimerActivator.onPlaybackStarted(bookId) { option ->
        Timber.d("Arming default sleep timer: option=${timerOptionLogLabel(option)}, bookId=$bookId, isPlaying=${_isPlaying.value}")
        applyTimer(option, activationSource = TimerActivationSource.SCHEDULED)
      }
    }

    private fun timerOptionLogLabel(option: TimerOption): String =
      when (option) {
        is DurationTimerOption -> "DurationTimerOption"
        is ChaptersTimerOption -> "ChaptersTimerOption(${option.chapters})"
        SmartTimerOption -> "SmartTimerOption"
      }

    private fun reconcileDefaultTimer() {
      if (armDefaultTimerOnce()) return
      if (_isPlaying.value && defaultTimerActivator.isEligible()) scheduleDefaultTimerRetry()
    }

    private fun scheduleDefaultTimerRetry() {
      cancelDefaultTimerRetry()
      if (!_isPlaying.value) return
      if (_timerOption.value != null) return
      if (!defaultTimerActivator.isEligible()) return
      if (deferredTimer == null && preferences.getEffectiveTimerOption(playingBook.value?.id) == null) return

      defaultTimerRetryJob =
        scope.launch {
          var retryCount = 0
          while (
            isActive &&
            _isPlaying.value &&
            !isAmbientTailActive() &&
            _timerOption.value == null
          ) {
            if (retryCount >= MAX_SUPPRESSION_RETRY_ATTEMPTS) {
              Timber.w("Default timer retry cap reached; the next playback event re-arms it")
              break
            }
            retryCount++
            delay(SUPPRESSION_RETRY_INTERVAL_MS)
            if (
              isActive &&
              _isPlaying.value &&
              !isAmbientTailActive() &&
              _timerOption.value == null &&
              armDefaultTimerOnce()
            ) {
              break
            }
          }
        }
    }

    private fun cancelDefaultTimerRetry() {
      defaultTimerRetryJob?.cancel()
      defaultTimerRetryJob = null
    }

    private fun isAmbientTailActive(): Boolean =
      ambientTailController.isAmbientTailPlaying.value ||
        player.currentMediaId?.startsWith(AMBIENT_MEDIA_ID_PREFIX) == true

    fun refreshTimer() = adjustTimer(totalPosition.value)

    // a chapter that simply played through: the countdown keeps running, only the
    // visible count shrinks to the chapters left to the target
    private fun shrinkChaptersOption(position: Double) {
      val option = _timerOption.value as? ChaptersTimerOption ?: return
      val remaining = remainingToTarget(position) ?: return
      if (remaining != option.chapters) _timerOption.value = ChaptersTimerOption(remaining)
    }

    private fun adjustTimer(
      position: Double,
      retarget: Boolean = false,
    ) {
      when (val option = _timerOption.value) {
        is ChaptersTimerOption -> {
          val book = playingBook.value ?: return
          if (book.chapters.isEmpty()) return

          val remaining =
            if (retarget) {
              null
            } else {
              remainingToTarget(position)
            }

          if (remaining == null) {
            val effective = effectiveChapters(book, position, option.chapters)
            if (effective != option.chapters) _timerOption.value = ChaptersTimerOption(effective)

            timerTargetChapterId = targetChapterId(book, position, effective)
            scheduleChaptersTimer(book, position, effective)
            return
          }

          if (remaining != option.chapters) _timerOption.value = ChaptersTimerOption(remaining)

          scheduleChaptersTimer(book, position, remaining)
        }

        is DurationTimerOption, SmartTimerOption, null -> {}
      }
    }

    private fun remainingToTarget(position: Double): Int? {
      val targetId = timerTargetChapterId ?: return null
      val book = playingBook.value ?: return null
      val targetIndex = book.chapters.indexOfFirst { it.id == targetId }.takeIf { it >= 0 } ?: return null

      return (targetIndex - calculateChapterIndex(book, position) + 1).coerceAtLeast(1)
    }

    // a count past the chapters left would leave the timer believing the target chapter
    // is still ahead, so the outro of the last chapter would not be held
    private fun effectiveChapters(
      book: DetailedItem,
      position: Double,
      chapters: Int,
    ): Int = chapters.coerceIn(1, book.chapters.size - calculateChapterIndex(book, position))

    private fun targetChapterId(
      book: DetailedItem,
      position: Double,
      chapters: Int,
    ): String? =
      book
        .chapters
        .getOrNull((calculateChapterIndex(book, position) + chapters - 1).coerceAtMost(book.chapters.lastIndex))
        ?.id
        ?.takeIf { it.isNotEmpty() }

    private fun scheduleChaptersTimer(
      book: DetailedItem,
      position: Double,
      chapters: Int,
    ) {
      val delay =
        PlaybackGeometry.remainingInChapters(
          book = book,
          totalPosition = position,
          chapters = chapters,
          speed = preferences.getPlaybackSpeed(),
          autoSkip = autoSkipPreferences.get(book.id),
        ) ?: return

      scheduleServiceTimer(delay, ChaptersTimerOption(chapters))
    }

    private companion object {
      private const val PROGRESS_UPDATE_INTERVAL_MS = 500L
      private const val SUPPRESSION_RETRY_INTERVAL_MS = 30_000L
      private const val MAX_SUPPRESSION_RETRY_ATTEMPTS = 2_880

      private fun getSeekTime(seconds: Int?): Long = seconds?.toLong() ?: 30L
    }
  }
