package org.grakovne.lissen.playback.service

import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.MediaProgress
import org.grakovne.lissen.domain.PlaybackProgress
import org.grakovne.lissen.domain.PlaybackSession
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.PlaybackCommand
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.PlaybackGeometry
import org.grakovne.lissen.playback.service.PlaybackService.Companion.CHAPTER_START_MS
import org.grakovne.lissen.playback.smart.isAmbientMediaActive
import timber.log.Timber
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

@Singleton
class PlaybackSynchronizationService
  internal constructor(
    private val exoPlayer: ExoPlayer,
    private val mediaProvider: LissenMediaProvider,
    private val sharedPreferences: SessionPreferences,
    private val syncState: SyncStateStore,
    private val outboxGate: OutboxGate?,
    private val playbackPreferences: PlaybackPreferences?,
    private val playbackEventBus: PlaybackEventBus?,
    private val mediaRepositoryProvider: Provider<MediaRepository>?,
  ) : RunningComponent {
    @Inject
    constructor(
      exoPlayer: ExoPlayer,
      mediaProvider: LissenMediaProvider,
      sharedPreferences: SessionPreferences,
      syncState: SyncStateStore,
      outboxGate: OutboxGate,
      playbackPreferences: PlaybackPreferences,
      mediaRepositoryProvider: Provider<MediaRepository>,
      playbackEventBus: PlaybackEventBus,
    ) : this(
      exoPlayer,
      mediaProvider,
      sharedPreferences,
      syncState,
      outboxGate,
      playbackPreferences,
      playbackEventBus,
      mediaRepositoryProvider,
    )

    constructor(
      exoPlayer: ExoPlayer,
      mediaProvider: LissenMediaProvider,
      sharedPreferences: SessionPreferences,
      syncState: SyncStateStore,
    ) : this(
      exoPlayer,
      mediaProvider,
      sharedPreferences,
      syncState,
      null,
      null,
      null,
      null,
    )

    private var listeningMark = ListeningMark(playingSince = null, unsyncedMs = 0)
    private val serviceScope = MainScope()
    private val syncEpoch = AtomicLong(0L)

    @VisibleForTesting
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private var syncJob: Job? = null
    private var foregroundRefreshJob: Job? = null
    private var backgroundRefreshJob: Job? = null
    private var refreshSeekTarget: Pair<Int, Long>? = null
    private var refreshAdoptedPosition: Pair<Int, Long>? = null
    private val syncRunner = CoalescingRunner<SyncSnapshot>()

    @Volatile
    private var syncSuspendedForFlush = false

    init {
      exoPlayer.addListener(
        object : Player.Listener {
          override fun onPlayWhenReadyChanged(
            playWhenReady: Boolean,
            reason: Int,
          ) {
            if (playWhenReady && !exoPlayer.isAmbientMediaActive()) {
              syncSuspendedForFlush = false
            }
          }

          override fun onEvents(
            player: Player,
            events: Player.Events,
          ) {
            if (player.playWhenReady && events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED) && !exoPlayer.isAmbientMediaActive()) {
              syncSuspendedForFlush = false
            }
            if (syncEvents.any(events::contains)) {
              handleSyncEvent()
            }
          }

          override fun onPlayerError(error: PlaybackException) {
            refreshSeekTarget = null
          }

          override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
          ) {
            if (exoPlayer.isAmbientMediaActive() || syncSuspendedForFlush) return
            // a queue swap and the prepare seek's adjustment carry other reasons
            if (reason != Player.DISCONTINUITY_REASON_SEEK) return
            // the foreground/background refresh seeks to a position the server already has: reporting it
            // back would open a session for nothing and could drop a finished mark. The
            // position stays adopted until the player leaves it, so the events the seek
            // itself raises do not sync it either. Media3 may clamp a target slightly past
            // the decoded item duration to the item end, so match clamped targets too.
            val pendingTarget = refreshSeekTarget
            val landedPosition = newPosition.mediaItemIndex to newPosition.positionMs
            val matchesExact = pendingTarget == landedPosition
            val matchesClampedEnd =
              pendingTarget != null &&
                pendingTarget.first == newPosition.mediaItemIndex &&
                exoPlayer.duration != C.TIME_UNSET &&
                newPosition.positionMs >= (exoPlayer.duration - REFRESH_SEEK_CLAMP_TOLERANCE_MS).coerceAtLeast(0L) &&
                pendingTarget.second >= newPosition.positionMs
            if (matchesExact || matchesClampedEnd) {
              refreshAdoptedPosition = landedPosition
              refreshSeekTarget = null
              return
            }
            refreshSeekTarget = null
            refreshAdoptedPosition = null
            syncState.update { it.engage() }
            // a seek while buffering raises no other event
            handleSyncEvent()
          }
        },
      )
    }

    override fun onCreate() {
      ProcessLifecycleOwner
        .get()
        .lifecycle
        .addObserver(
          LifecycleEventObserver { _, event ->
            when (event) {
              Lifecycle.Event.ON_START -> {
                onForeground()
              }

              Lifecycle.Event.ON_STOP -> {
                onBackground()
              }

              else -> {}
            }
          },
        )
    }

    @VisibleForTesting
    internal fun onForeground() {
      if (foregroundRefreshJob?.isActive == true) return
      foregroundRefreshJob =
        serviceScope.launch {
          if (mediaProvider.isForceCacheEnabled()) return@launch
          refreshPausedProgress()

          // a mark dropped elsewhere must not come back with the next sync
          if (!mediaProvider.isForceCacheEnabled()) {
            syncState.value.item?.let { item ->
              withContext(ioDispatcher) { mediaProvider.updateFinished(item) }
            }
          }
        }
    }

    @VisibleForTesting
    internal fun onBackground() {
      foregroundRefreshJob?.cancel()
      foregroundRefreshJob = null
    }

    fun requestBackgroundRefresh(
      suppressSeek: Boolean = false,
      refreshFinishedMark: Boolean = false,
    ) {
      if (syncSuspendedForFlush) return
      backgroundRefreshJob?.cancel()
      backgroundRefreshJob =
        serviceScope.launch {
          try {
            val item = syncState.value.item ?: return@launch
            if (syncSuspendedForFlush || mediaProvider.isForceCacheEnabled()) return@launch

            val preFetchSnapshot =
              if (
                !suppressSeek &&
                !syncState.value.engaged &&
                !exoPlayer.isPlaying &&
                !exoPlayer.playWhenReady &&
                exoPlayer.playbackState != Player.STATE_IDLE &&
                !exoPlayer.isAmbientMediaActive()
              ) {
                currentPosition(item)
              } else {
                null
              }

            val preFetchGeneration = outboxGate?.generation()
            val refreshed =
              withContext(ioDispatcher) {
                mediaProvider
                  .fetchBookFromServer(item.id, item.libraryType, preserveLocalFileIds = true)
                  .foldAsync(
                    onSuccess = { fetched ->
                      if (preFetchGeneration != null) {
                        mediaProvider.persistReconciledCachedBook(fetched, preFetchGeneration)
                      } else {
                        mediaProvider.persistReconciledCachedBook(fetched)
                      }
                      fetched
                    },
                    onFailure = { null },
                  )
              }

            if (refreshFinishedMark && !mediaProvider.isForceCacheEnabled() && syncState.value.item?.id == item.id) {
              withContext(ioDispatcher) { mediaProvider.updateFinished(item) }
            }

            val refreshedItem = refreshed?.takeIf { it.id == item.id } ?: return@launch
            if (
              suppressSeek ||
              syncState.value.item?.id != item.id ||
              syncState.value.engaged ||
              exoPlayer.isPlaying ||
              exoPlayer.playWhenReady ||
              exoPlayer.playbackState == Player.STATE_IDLE ||
              exoPlayer.isAmbientMediaActive() ||
              syncSuspendedForFlush
            ) {
              return@launch
            }

            val snapshot = preFetchSnapshot ?: currentPosition(item) ?: return@launch
            if (preFetchSnapshot != null && currentPosition(item) != preFetchSnapshot) return@launch

            if (refreshedItem.files != item.files || refreshedItem.chapters != item.chapters) {
              rebuildQueueWithRefreshedStructureIfEligible(
                item = item,
                refreshed = refreshedItem,
                snapshot = snapshot,
              )
              return@launch
            }

            applyRefreshedProgressIfEligible(
              item = item,
              refreshed = refreshedItem,
              snapshot = snapshot,
              requireUnengaged = true,
            )
          } finally {
            if (backgroundRefreshJob === coroutineContext[Job]) {
              backgroundRefreshJob = null
            }
          }
        }
    }

    // The loaded queue stays in place while the process lives, so a book listened to on
    // another device in the meantime would otherwise resume from this stale position and
    // sync it back. Only a paused queue is pulled forward, and only to a position the
    // server reports ahead of the player's: a cached or stale answer must never rewind
    // the player. The fetch itself never blocks playback, and a seek made while it runs
    // leaves the position alone.
    private suspend fun refreshPausedProgress() {
      val item = syncState.value.item ?: return
      if (exoPlayer.isPlaying || exoPlayer.playWhenReady) return
      if (exoPlayer.playbackState == Player.STATE_IDLE) return
      if (exoPlayer.isAmbientMediaActive() || syncSuspendedForFlush) return
      val snapshot = currentPosition(item) ?: return

      val preFetchGeneration = outboxGate?.generation()
      val refreshed =
        withContext(ioDispatcher) {
          mediaProvider
            .fetchBookFromServer(item.id, item.libraryType, preserveLocalFileIds = true)
            .foldAsync(
              onSuccess = { fetched ->
                if (preFetchGeneration != null) {
                  mediaProvider.persistReconciledCachedBook(fetched, preFetchGeneration)
                } else {
                  mediaProvider.persistReconciledCachedBook(fetched)
                }
                fetched
              },
              onFailure = { null },
            )
        } ?: return

      val refreshedItem = refreshed.takeIf { it.id == item.id } ?: return
      applyRefreshedProgressIfEligible(
        item = item,
        refreshed = refreshedItem,
        snapshot = snapshot,
        requireUnengaged = false,
      )
    }

    private suspend fun rebuildQueueWithRefreshedStructureIfEligible(
      item: DetailedItem,
      refreshed: DetailedItem,
      snapshot: PositionSnapshot,
    ) {
      if (!canSeekRefreshedItem(item, snapshot, requireUnengaged = true)) return
      val hasPendingSync = withContext(ioDispatcher) { mediaProvider.hasPendingLocalSync(item.id) }
      if (!canSeekRefreshedItem(item, snapshot, requireUnengaged = true)) return

      val preservedTime = translateToLoadedTimeline(item, refreshed, snapshot.totalPosition) ?: snapshot.totalPosition
      val refreshedProgress = refreshed.progress
      val canAdoptForwardProgress =
        !hasPendingSync &&
          refreshedProgress != null &&
          (
            refreshedProgress.isFinished ||
              refreshedProgress.currentTime - preservedTime > PROGRESS_REFRESH_THRESHOLD_S
          )
      val effectiveProgress =
        when {
          canAdoptForwardProgress -> refreshedProgress
          item.progress != null -> item.progress.copy(currentTime = preservedTime)
          preservedTime > 0.0 -> MediaProgress(currentTime = preservedTime, isFinished = false, lastUpdate = 0L)
          else -> null
        }
      val rebuiltItem = refreshed.copy(progress = effectiveProgress)

      Timber.d("Background refresh: rebuilding paused queue for ${item.id} after file/chapter update")
      playbackPreferences?.savePlayingItem(rebuiltItem)
      val mediaRepository = mediaRepositoryProvider?.get()
      if (mediaRepository != null) {
        mediaRepository.applyBackgroundReconciledBook(rebuiltItem)
      } else {
        playbackEventBus?.send(
          PlaybackCommand.PreparePlayback(
            book = rebuiltItem,
            reconcileInBackground = false,
            suppressBackgroundSeek = true,
          ),
        )
      }
    }

    private suspend fun applyRefreshedProgressIfEligible(
      item: DetailedItem,
      refreshed: DetailedItem,
      snapshot: PositionSnapshot,
      requireUnengaged: Boolean,
    ) {
      val refreshedProgress = refreshed.progress ?: return
      val translatedPosition = translateToLoadedTimeline(refreshed, item, refreshedProgress.currentTime)
      val isForward =
        translatedPosition != null &&
          translatedPosition - snapshot.totalPosition > PROGRESS_REFRESH_THRESHOLD_S
      if (!refreshedProgress.isFinished && !isForward) return

      if (!canSeekRefreshedItem(item, snapshot, requireUnengaged)) return

      val hasPendingSync = withContext(ioDispatcher) { mediaProvider.hasPendingLocalSync(item.id) }
      if (hasPendingSync || !canSeekRefreshedItem(item, snapshot, requireUnengaged)) return

      val target =
        if (isForward) {
          PlaybackGeometry.resolveSeek(item, from = snapshot.totalPosition, to = translatedPosition)
        } else {
          null
        }
      if (target != null && target.totalPosition - snapshot.totalPosition > PROGRESS_REFRESH_THRESHOLD_S) {
        Timber.d("Progress refresh: seeking ${item.id} from ${snapshot.totalPosition.toInt()}s to ${target.totalPosition.toInt()}s")
        val adoptedProgress = refreshedProgress.copy(currentTime = target.totalPosition)
        val _ = syncState.update { state -> state.copy(item = state.item?.copy(progress = adoptedProgress)) }
        refreshSeekTarget = target.chapterIndex to target.chapterPositionMs
        exoPlayer.seekTo(target.chapterIndex, target.chapterPositionMs)
      } else if (refreshedProgress.isFinished) {
        Timber.d("Progress refresh: adopting finished progress for ${item.id}")
        val adoptedProgress = refreshedProgress.copy(currentTime = translatedPosition ?: snapshot.totalPosition)
        val _ = syncState.update { state -> state.copy(item = state.item?.copy(progress = adoptedProgress)) }
        refreshAdoptedPosition = snapshot.chapterIndex to snapshot.positionMs
      }
    }

    private fun canSeekRefreshedItem(
      item: DetailedItem,
      snapshot: PositionSnapshot,
      requireUnengaged: Boolean,
    ): Boolean {
      if (syncState.value.item?.id != item.id) return false
      if (requireUnengaged && syncState.value.engaged) return false
      if (exoPlayer.isPlaying || exoPlayer.playWhenReady) return false
      if (exoPlayer.playbackState == Player.STATE_IDLE) return false
      if (exoPlayer.isAmbientMediaActive() || syncSuspendedForFlush) return false
      return currentPosition(item) == snapshot
    }

    private fun translateToLoadedTimeline(
      refreshed: DetailedItem,
      loaded: DetailedItem,
      refreshedTotalPosition: Double,
    ): Double? {
      if (refreshed.chapters.isEmpty() || loaded.chapters.isEmpty()) return null
      val refreshedProgress = PlaybackGeometry.chapterProgress(refreshed, refreshedTotalPosition)
      val refreshedChapter = refreshed.chapters.getOrNull(refreshedProgress.index) ?: return null
      val loadedChapter = loaded.chapters.find { it.id == refreshedChapter.id } ?: return null
      val offset = refreshedProgress.position.coerceIn(0.0, loadedChapter.duration.coerceAtLeast(0.0))
      return loadedChapter.start + offset
    }

    // The queue index and the file position in milliseconds, compared exactly: both are
    // integers and stay put while paused. The total position is derived from the queue
    // itself, not from item metadata, whose extras a media source may drop.
    private data class PositionSnapshot(
      val chapterIndex: Int,
      val positionMs: Long,
      val totalPosition: Double,
    )

    private fun currentPosition(item: DetailedItem): PositionSnapshot? =
      exoPlayer.currentMediaItem?.let {
        PositionSnapshot(
          chapterIndex = exoPlayer.currentMediaItemIndex,
          positionMs = exoPlayer.currentPosition,
          totalPosition = PlaybackGeometry.totalPosition(item, exoPlayer.currentMediaItemIndex, exoPlayer.currentPosition / 1000.0),
        )
      }

    fun startPlaybackSynchronization(item: DetailedItem) {
      Timber.d("Starting playback synchronization for ${item.id}")
      syncEpoch.incrementAndGet()
      syncSuspendedForFlush = false
      serviceScope.coroutineContext.cancelChildren()
      syncJob = null
      foregroundRefreshJob = null
      backgroundRefreshJob = null
      refreshSeekTarget = null
      refreshAdoptedPosition = null
      val _ = syncState.update { it.start(item) }
      listeningMark = listeningMark.copy(playingSince = null)
    }

    fun cancelSynchronization() {
      Timber.d("Cancelling playback synchronization for ${syncState.value.item?.id}")
      syncEpoch.incrementAndGet()
      syncSuspendedForFlush = false
      serviceScope.coroutineContext.cancelChildren()
      syncJob = null
      foregroundRefreshJob = null
      backgroundRefreshJob = null
      refreshSeekTarget = null
      refreshAdoptedPosition = null
      listeningMark = listeningMark.copy(playingSince = null)
      val _ = syncState.update { it.cancel() }
    }

    fun suspendSyncForExpirySeek() {
      syncEpoch.incrementAndGet()
      syncSuspendedForFlush = true
      serviceScope.coroutineContext.cancelChildren()
      syncJob = null
      foregroundRefreshJob = null
      backgroundRefreshJob = null
      refreshSeekTarget = null
      refreshAdoptedPosition = null
      val nowMs = runCatching { SystemClock.elapsedRealtime() }.getOrNull()
      listeningMark =
        if (nowMs != null) {
          accumulateListening(listeningMark, isPlaying = false, now = nowMs)
        } else {
          listeningMark.copy(playingSince = null)
        }
    }

    fun resetForManualMark(bookId: String) {
      val currentItem = syncState.value.item
      if (currentItem?.id != bookId && syncState.value.localSession?.itemId != bookId) return

      Timber.d("Resetting playback synchronization for manual mark on $bookId")
      syncEpoch.incrementAndGet()
      if (currentItem?.id == bookId) {
        suspendSyncForExpirySeek()
        listeningMark = ListeningMark(playingSince = null, unsyncedMs = 0)
      }
      val _ =
        syncState.update { state ->
          when {
            state.item?.id == bookId -> state.start(state.item)
            state.localSession?.itemId == bookId -> state.releaseLocal()
            else -> state
          }
        }
    }

    private fun handleSyncEvent() {
      if (exoPlayer.isAmbientMediaActive() || syncSuspendedForFlush) return
      serviceScope.launch { runSync() }

      if (syncJob?.isActive == true) return

      syncJob =
        serviceScope
          .launch {
            while (isActive && exoPlayer.syncTicking && !exoPlayer.isAmbientMediaActive() && !syncSuspendedForFlush) {
              delay(chooseSyncInterval(exoPlayer.duration, exoPlayer.currentPosition))

              runSync()
            }
          }.also { job ->
            job.invokeOnCompletion { syncJob = null }
          }
    }

    /**
     * Flushes an exact paused position for [item] and suspends periodic sync before the player
     * queue is swapped (e.g., to a procedural ambient sound tail).
     */
    suspend fun flushPausedProgressAndSuspendSync(
      item: DetailedItem,
      totalSeconds: Double,
      chapterSeconds: Double,
    ) {
      syncSuspendedForFlush = true
      serviceScope.coroutineContext.cancelChildren()
      syncJob = null
      foregroundRefreshJob = null
      backgroundRefreshJob = null
      refreshSeekTarget = null
      refreshAdoptedPosition = null

      if (item.chapters.isEmpty()) return

      val nowMs = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
      listeningMark = accumulateListening(listeningMark, isPlaying = false, now = nowMs)

      val completed = CompletableDeferred<Unit>()
      val chapterIndex = calculateChapterIndex(item, totalSeconds).coerceIn(0, item.chapters.lastIndex)
      val snapshot =
        SyncSnapshot(
          progress = PlaybackProgress(currentTotalTime = totalSeconds, currentChapterTime = chapterSeconds),
          timeListened = listeningMark.unsyncedMs / 1000.0,
          paused = true,
          chapter = ReportedChapter(item, chapterIndex),
          onCompleted = completed,
          generation = outboxGate?.generation(),
          epoch = syncEpoch.get(),
        )

      syncRunner.enqueueMandatory(snapshot)
      while (!completed.isCompleted) {
        drainSyncs(item)
        if (!completed.isCompleted) {
          yield()
        }
        if (!completed.isCompleted) {
          delay(FLUSH_DRAIN_POLL_MS)
        }
      }
      completed.await()
    }

    /**
     * Reports chapter [chapterIndex] as fully played, for a chapter left before its end. It is
     * queued on the caller's thread as mandatory, so the sync of the next chapter neither drops
     * it nor overtakes it. The listening time stays with the regular syncs.
     */
    fun reportChapterEnd(chapterIndex: Int) {
      if (exoPlayer.isAmbientMediaActive() || syncSuspendedForFlush) return
      val currentItem = syncState.value.item ?: return
      val chapter = currentItem.chapters.getOrNull(chapterIndex) ?: return

      val snapshot =
        SyncSnapshot(
          progress = PlaybackProgress(currentTotalTime = chapter.end, currentChapterTime = chapter.duration),
          timeListened = 0.0,
          paused = false,
          chapter = ReportedChapter(currentItem, chapterIndex),
          generation = outboxGate?.generation(),
          epoch = syncEpoch.get(),
        )

      Timber.d("Reporting the end of chapter $chapterIndex of ${currentItem.id}")

      syncRunner.enqueueMandatory(snapshot)
      serviceScope.launch { drainSyncs(currentItem) }
    }

    private suspend fun runSync() {
      if (exoPlayer.isAmbientMediaActive() || syncSuspendedForFlush) return
      val overallProgress = getProgress(exoPlayer) ?: return
      val currentItem = syncState.value.item ?: return

      Timber.d("Trying to sync $overallProgress for ${currentItem.id}")

      // before the return below: a pause that lands on the very start still ends the listening stretch
      listeningMark = accumulateListening(listeningMark, exoPlayer.isPlaying, SystemClock.elapsedRealtime())
      // before the return below: an early pause after play from the start must still report
      if (exoPlayer.playWhenReady) {
        val _ = syncState.update { it.engage() }
      }

      if (overallProgress.currentTotalTime == 0.0) {
        Timber.d("Skipping sync for ${currentItem.id} due to playing doesn't started ")
        return
      }

      // the stored position, sent back truncated to ms, makes the server drop the finished mark
      if (!syncState.value.engaged) {
        Timber.d("Skipping sync for ${currentItem.id}: the queue is still where it was prepared")
        return
      }

      // a refresh seek has not landed yet: reporting the position before it would write
      // the stale one back over the server's newer progress
      if (refreshSeekTarget != null) return

      // parked on the position the refresh just adopted from the server: nothing to report
      // until the player leaves it
      if (refreshAdoptedPosition != null) {
        if (currentPosition(currentItem)?.let { it.chapterIndex to it.positionMs } == refreshAdoptedPosition) return
        refreshAdoptedPosition = null
      }

      val snapshot =
        SyncSnapshot(
          progress = overallProgress,
          timeListened = listeningMark.unsyncedMs / 1000.0,
          paused = exoPlayer.syncTicking.not(),
          generation = outboxGate?.generation(),
          epoch = syncEpoch.get(),
        )

      // before the thread switch, in order with the mandatory reports
      syncRunner.offer(snapshot)
      drainSyncs(currentItem)
    }

    private suspend fun drainSyncs(currentItem: DetailedItem) =
      withContext(ioDispatcher) {
        syncRunner.drain { snapshot ->
          try {
            val item = snapshot.itemOr(currentItem)

            when (item.id) {
              currentItem.id -> {
                try {
                  performSync(item, snapshot)
                } catch (e: CancellationException) {
                  throw e
                } catch (e: Exception) {
                  Timber.e(e, "Error during sync")
                }
              }

              // the item was left before its report went out: a session opened for it would never close
              else -> {
                Timber.d("Dropping a report for ${item.id}: ${currentItem.id} is playing now")
              }
            }
          } finally {
            snapshot.onCompleted?.complete(Unit)
          }
        }
      }

    private suspend fun performSync(
      currentItem: DetailedItem,
      snapshot: SyncSnapshot,
    ) {
      currentCoroutineContext().ensureActive()
      if (snapshot.epoch != syncEpoch.get()) return
      val expectedGeneration = snapshot.generation ?: outboxGate?.generation()
      if (expectedGeneration != null && outboxGate != null && outboxGate.generation() != expectedGeneration) return

      val chapterIndex = snapshot.chapterIndexIn(currentItem)
      val localPreferred = mediaProvider.isLocalPlaybackPreferred(currentItem, chapterIndex)
      val current = syncState.value

      // only a non-preferred local session retries the server to upgrade back to a remote session
      if (current.sessionStale(currentItem.id, chapterIndex) || (!localPreferred && current.localSession != null)) {
        openPlaybackSession(currentItem, snapshot.progress, chapterIndex, localPreferred)
      } else if (localPreferred && current.localSession != null && !current.localPreferred) {
        val _ =
          syncState.update {
            val local = it.localSession ?: return@update it
            it.adopt(
              opened = local,
              chapterIndex = chapterIndex,
              localPreferred = true,
              libraryType = currentItem.libraryType,
            )
          }
      }

      currentCoroutineContext().ensureActive()
      if (snapshot.epoch != syncEpoch.get()) return
      if (expectedGeneration != null && outboxGate != null && outboxGate.generation() != expectedGeneration) return

      syncState.value.session?.let { session ->
        syncSnapshot(session, currentItem, chapterIndex, snapshot, localPreferred, expectedGeneration)
      }

      // nothing retries while paused, so the offline row is passed to the uploader now
      if (snapshot.paused && snapshot.epoch == syncEpoch.get()) {
        val _ = syncState.update { it.releaseLocal() }
      }
    }

    /** A dead session is replaced. While the server is unreachable, a local session starts where the connection was lost. */
    private suspend fun syncSnapshot(
      session: PlaybackSession,
      item: DetailedItem,
      chapterIndex: Int,
      snapshot: SyncSnapshot,
      localPreferred: Boolean,
      expectedGeneration: Long?,
    ) {
      val result =
        if (expectedGeneration != null) {
          mediaProvider.syncProgress(
            session = session,
            detailedItem = item,
            chapterIndex = chapterIndex,
            progress = snapshot.progress,
            timeListened = snapshot.timeListened,
            allowZeroListening = snapshot.chapter != null,
            expectedGeneration = expectedGeneration,
          )
        } else {
          mediaProvider.syncProgress(
            session = session,
            detailedItem = item,
            chapterIndex = chapterIndex,
            progress = snapshot.progress,
            timeListened = snapshot.timeListened,
            allowZeroListening = snapshot.chapter != null,
          )
        }
      result.foldAsync(
        onSuccess = { markSynced(snapshot) },
        onFailure = { error ->
          when (error.code) {
            OperationError.NotFoundError,
            OperationError.NetworkError,
            -> {
              if (snapshot.epoch != syncEpoch.get()) return@foldAsync
              openPlaybackSession(item, snapshot.progress, chapterIndex, localPreferred)
              syncState.value.localSession?.let { local ->
                syncSnapshot(local, item, chapterIndex, snapshot, localPreferred, expectedGeneration)
              }
            }

            else -> {}
          }
        },
      )
    }

    private suspend fun markSynced(snapshot: SyncSnapshot) =
      withContext(serviceScope.coroutineContext) {
        val sentMs = (snapshot.timeListened * 1000).toLong()
        listeningMark = listeningMark.copy(unsyncedMs = listeningMark.unsyncedMs - sentMs)
      }

    private suspend fun openPlaybackSession(
      item: DetailedItem,
      overallProgress: PlaybackProgress,
      chapterIndex: Int,
      localPreferred: Boolean,
    ) {
      val chapterId = item.chapters.getOrNull(chapterIndex)?.id ?: return
      Timber.d(
        "Opening new playback session for ${item.id} at position=${overallProgress.currentTotalTime.toInt()}s (localPreferred=$localPreferred)",
      )

      mediaProvider
        .startPlayback(
          itemId = item.id,
          deviceId = sharedPreferences.getDeviceId(),
          supportedMimeTypes = MimeTypeProvider.getSupportedMimeTypes(),
          chapterId = chapterId,
          libraryType = item.libraryType,
          preferLocal = localPreferred,
        ).fold(
          onSuccess = { opened ->
            val _ =
              syncState.update {
                it.adopt(
                  opened = opened,
                  chapterIndex = chapterIndex,
                  localPreferred = localPreferred,
                  libraryType = item.libraryType,
                )
              }
          },
          onFailure = {},
        )
    }

    private fun getProgress(exoPlayer: ExoPlayer): PlaybackProgress? =
      exoPlayer.currentMediaItem
        ?.chapterStartMs()
        ?.let { currentChapterOffsetMs ->
          PlaybackProgress(
            currentTotalTime = (currentChapterOffsetMs + exoPlayer.currentPosition) / 1000.0,
            currentChapterTime = exoPlayer.currentPosition / 1000.0,
          )
        }

    companion object {
      private const val FLUSH_DRAIN_POLL_MS = 10L
      private val syncEvents =
        listOf(
          Player.EVENT_MEDIA_ITEM_TRANSITION,
          Player.EVENT_PLAYBACK_STATE_CHANGED,
          Player.EVENT_IS_PLAYING_CHANGED,
        )
    }
  }

/** The sync ticker runs while the player intends to play. A pause or the end of the item stops it. */
private val Player.syncTicking: Boolean
  get() = playWhenReady && playbackState != Player.STATE_ENDED

private data class SyncSnapshot(
  val progress: PlaybackProgress,
  val timeListened: Double,
  val paused: Boolean,
  val chapter: ReportedChapter? = null,
  val onCompleted: CompletableDeferred<Unit>? = null,
  val generation: Long? = null,
  val epoch: Long = 0L,
) {
  fun itemOr(current: DetailedItem): DetailedItem = chapter?.item ?: current

  fun chapterIndexIn(item: DetailedItem): Int = chapter?.index ?: calculateChapterIndex(item, progress.currentTotalTime)
}

private data class ReportedChapter(
  val item: DetailedItem,
  val index: Int,
)

internal const val SYNC_INTERVAL_LONG = 45_000L
internal const val SYNC_INTERVAL_SHORT = 5_000L

private const val PROGRESS_REFRESH_THRESHOLD_S = 2.0
private const val REFRESH_SEEK_CLAMP_TOLERANCE_MS = 1_000L

private const val SHORT_SYNC_WINDOW_MS = 90_000L

internal fun chooseSyncInterval(
  durationMs: Long,
  positionMs: Long,
): Long {
  val nearStart = positionMs < SHORT_SYNC_WINDOW_MS
  val nearEnd = durationMs != C.TIME_UNSET && durationMs - positionMs < SHORT_SYNC_WINDOW_MS

  return when (nearStart || nearEnd) {
    true -> SYNC_INTERVAL_SHORT
    false -> SYNC_INTERVAL_LONG
  }
}
