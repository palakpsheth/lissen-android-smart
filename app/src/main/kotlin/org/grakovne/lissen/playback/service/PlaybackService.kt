package org.grakovne.lissen.playback.service

import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.content.ExternalCoverProvider
import org.grakovne.lissen.content.cache.common.CHAPTER_FILE_OVERLAP_EPSILON
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.PlayingChapter
import org.grakovne.lissen.domain.SmartSleepPhase
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.TimerOption
import org.grakovne.lissen.playback.MediaLibrarySessionProvider
import org.grakovne.lissen.playback.MediaRepository
import org.grakovne.lissen.playback.PlaybackCommand
import org.grakovne.lissen.playback.PlaybackEvent
import org.grakovne.lissen.playback.PlaybackEventBus
import org.grakovne.lissen.playback.PlaybackGeometry
import org.grakovne.lissen.playback.SleepTimerFadeService
import org.grakovne.lissen.playback.isInRestartWindow
import org.grakovne.lissen.playback.smart.ActiveMediaControllers
import org.grakovne.lissen.playback.smart.AmbientTailController
import org.grakovne.lissen.playback.smart.SmartSleepTimerService
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class PlaybackService : MediaLibraryService() {
  @Inject
  lateinit var exoPlayer: ExoPlayer

  @Inject
  lateinit var mediaLibrarySessionProvider: MediaLibrarySessionProvider

  @Inject
  lateinit var playbackSynchronizationService: PlaybackSynchronizationService

  @Inject
  lateinit var playbackTimer: PlaybackTimer

  @Inject
  lateinit var playbackEventBus: PlaybackEventBus

  @Inject
  lateinit var sleepTimerFadeService: SleepTimerFadeService

  @Inject
  lateinit var ambientTailController: AmbientTailController

  @Inject
  lateinit var smartSleepTimerService: SmartSleepTimerService

  @Inject
  lateinit var activeMediaControllers: ActiveMediaControllers

  @Inject
  lateinit var mediaRepository: MediaRepository

  private var session: MediaLibrarySession? = null

  private val playerServiceScope = MainScope()

  @OptIn(UnstableApi::class)
  override fun onCreate() {
    super.onCreate()
    Timber.d("PlaybackService created")

    exoPlayer.setWakeMode(C.WAKE_MODE_LOCAL)
    session = getSession()

    playerServiceScope.launch {
      playbackEventBus.commands.collect { command ->
        when (command) {
          is PlaybackCommand.PreparePlayback -> {
            if (command.refreshOnly) {
              Timber.d("Command received: PREPARE_PLAYBACK (refreshOnly) bookId=${command.book.id}")
              playbackSynchronizationService.requestBackgroundRefresh(suppressSeek = command.suppressBackgroundSeek)
            } else {
              Timber.d(
                "Command received: PREPARE_PLAYBACK bookId=${command.book.id}, reconcileInBackground=${command.reconcileInBackground}",
              )
              preparePlayback(
                book = command.book,
                reconcileInBackground = command.reconcileInBackground,
                suppressBackgroundSeek = command.suppressBackgroundSeek,
              )
            }
          }

          is PlaybackCommand.SetTimer -> {
            Timber.d("Command received: SET_TIMER delay=${command.delay}")
            setTimer(command.delay, command.option)
          }

          PlaybackCommand.CancelTimer -> {
            Timber.d("Command received: CANCEL_TIMER")
            cancelTimer()
          }

          is PlaybackCommand.StartSmartTimer -> {
            Timber.d("Command received: START_SMART_TIMER source=${command.source}")
            playbackTimer.stopTimer()
            smartSleepTimerService.startSmartTimer(command.source)
          }

          PlaybackCommand.StopSmartTimer -> {
            Timber.d("Command received: STOP_SMART_TIMER")
            smartSleepTimerService.stopSmartTimer()
          }

          is PlaybackCommand.StartCanaryFade -> {
            if (smartSleepTimerService.smartSleepPhase.value == SmartSleepPhase.CANARY_FADING) {
              Timber.d("Command received: START_CANARY_FADE fadeSeconds=${command.fadeSeconds}")
              sleepTimerFadeService.startCanaryFade(command.fadeSeconds)
              playbackTimer.startTimer(command.fadeSeconds.toDouble(), SmartTimerOption)
            } else {
              Timber.d("Ignoring stale START_CANARY_FADE command (phase=${smartSleepTimerService.smartSleepPhase.value})")
            }
          }

          PlaybackCommand.AmbientTailStopRequested -> {
            Timber.d("Command received: AMBIENT_TAIL_STOP_REQUESTED")
            ambientTailController.stopAndRestorePausedBook(earlyStop = true)
          }
        }
      }
    }
  }

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    super.onStartCommand(intent, flags, startId)
    return START_STICKY
  }

  override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = getSession()

  private fun getSession(): MediaLibrarySession =
    when (val currentSession = session) {
      null -> {
        mediaLibrarySessionProvider
          .provideMediaLibrarySession(this, playerServiceScope)
          .also { session = it }
      }

      else -> {
        currentSession
      }
    }

  override fun onDestroy() {
    Timber.d("PlaybackService destroyed")
    smartSleepTimerService.cancelPendingExpiry()
    smartSleepTimerService.stopSmartTimer()
    smartSleepTimerService.stopResetChime()
    ambientTailController.cancelWithoutRestore()
    playbackTimer.stopTimer()
    sleepTimerFadeService.cancelFadeAndRestore()
    activeMediaControllers.clear()
    mediaRepository.onServiceDestroyed()
    playbackSynchronizationService.cancelSynchronization()
    playerServiceScope.cancel()

    haltPlayback(exoPlayer)

    session?.release()
    session = null

    super.onDestroy()
  }

  @OptIn(UnstableApi::class)
  private suspend fun preparePlayback(
    book: DetailedItem,
    reconcileInBackground: Boolean = false,
    suppressBackgroundSeek: Boolean = false,
  ) {
    smartSleepTimerService.cancelPendingExpiry()
    ambientTailController.cancelWithoutRestore()
    exoPlayer.playWhenReady = false

    withContext(Dispatchers.IO) {
      if (book.chapters.isEmpty()) {
        Timber.w("Can't build playing queue: book has no chapters (bookId=${book.id})")

        withContext(Dispatchers.Main) {
          playbackSynchronizationService.startPlaybackSynchronization(book)
          if (reconcileInBackground) {
            playbackSynchronizationService.requestBackgroundRefresh(suppressSeek = suppressBackgroundSeek)
          }
        }
      } else {
        val itemsWithPosition = bookToChapterMediaItems(book)

        withContext(Dispatchers.Main) {
          exoPlayer.setMediaItems(itemsWithPosition.mediaItems)
          exoPlayer.prepare()
          exoPlayer.seekTo(itemsWithPosition.startIndex, itemsWithPosition.startPositionMs)

          // same main task as the queue swap, so no player event combines the old queue with the new item
          // after the seek, so it does not engage the item
          playbackSynchronizationService.startPlaybackSynchronization(book)
          if (reconcileInBackground) {
            playbackSynchronizationService.requestBackgroundRefresh(suppressSeek = suppressBackgroundSeek)
          }
        }
      }

      playbackEventBus.emit(PlaybackEvent.PlaybackReady(book.id))
    }
  }

  private fun setTimer(
    delay: Double,
    option: TimerOption,
  ) {
    if (option != SmartTimerOption) {
      smartSleepTimerService.stopSmartTimer()
    }
    playbackTimer.startTimer(delay, option)
    Timber.d("Timer started for ${delay * 1000} ms.")
  }

  private fun cancelTimer() {
    smartSleepTimerService.stopSmartTimer()
    playbackTimer.stopTimer()
    Timber.d("Timer canceled.")
  }

  companion object {
    const val FILE_SEGMENTS = "org.grakovne.lissen.player.service.FILE_SEGMENTS"
    const val CHAPTER_START_MS = "org.grakovne.lissen.player.service.CHAPTER_START_MS"

    internal fun resolveChapterToFiles(
      chapters: List<PlayingChapter>,
      files: List<BookFile>,
    ): List<ArrayList<FileClip>> = resolveChapterToFiles(chapters, files) { index, chapter, resolvedFiles -> resolvedFiles }

    internal fun <T> resolveChapterToFiles(
      chapters: List<PlayingChapter>,
      files: List<BookFile>,
      resolvedFilesConsumer: (Int, PlayingChapter, ArrayList<FileClip>) -> T,
    ): List<T> {
      if (files.isEmpty() || chapters.isEmpty()) return emptyList()

      val result = ArrayList<T>(chapters.size)

      val filesIterator = files.iterator()
      var currentFile = filesIterator.next()

      var allocatedFilesEnd = 0.0

      chapters.forEachIndexed { index, chapter ->
        // exact comparison: advancing on an epsilon would skip a file a chapter still overlaps
        while (currentFile.duration > 0.0 &&
          allocatedFilesEnd + currentFile.duration <= chapter.start &&
          filesIterator.hasNext()
        ) {
          allocatedFilesEnd += currentFile.duration
          currentFile = filesIterator.next()
        }

        val chapterClips = ArrayList<FileClip>(1)
        var outstandingPartStart = maxOf(chapter.start, allocatedFilesEnd)

        while (outstandingPartStart < chapter.end - CHAPTER_FILE_OVERLAP_EPSILON) {
          val currentFileEnd = allocatedFilesEnd + currentFile.duration
          val overlapEnd = minOf(chapter.end, currentFileEnd)

          if (CHAPTER_FILE_OVERLAP_EPSILON < overlapEnd - outstandingPartStart) {
            chapterClips.add(
              FileClip(
                fileId = currentFile.id,
                clipStart = maxOf(0.0, outstandingPartStart - allocatedFilesEnd),
                clipEnd = overlapEnd - allocatedFilesEnd,
                toFileEnd = currentFileEnd - overlapEnd <= CHAPTER_FILE_OVERLAP_EPSILON,
              ),
            )
          }

          if (currentFileEnd < chapter.end && filesIterator.hasNext()) {
            allocatedFilesEnd += currentFile.duration
            currentFile = filesIterator.next()
          } else {
            break
          }

          outstandingPartStart = maxOf(outstandingPartStart, overlapEnd)
        }

        if (chapterClips.isEmpty() && currentFile.duration > 0.0) {
          // a chapter shorter than the epsilon yields no clip in the walk above; keep the
          // piece it really covers of the file it sits on instead of an empty media item
          val clipStart = (chapter.start - allocatedFilesEnd).coerceIn(0.0, currentFile.duration)
          val clipEnd = (chapter.end - allocatedFilesEnd).coerceIn(clipStart, currentFile.duration)
          if (clipEnd > clipStart) {
            chapterClips.add(FileClip(fileId = currentFile.id, clipStart = clipStart, clipEnd = clipEnd))
          }
        }
        result.add(resolvedFilesConsumer(index, chapter, chapterClips))
      }

      return result
    }

    @UnstableApi
    fun bookToChapterMediaItems(book: DetailedItem): MediaItemsWithStartPosition {
      val resume = PlaybackGeometry.resumePosition(book, book.progress?.currentTime, book::isInRestartWindow)

      val chapterMediaItems =
        resolveChapterToFiles(chapters = book.chapters, files = book.files) { index, chapter, resolvedFiles ->
          MediaItem
            .Builder()
            .setMediaId(LissenMediaSourceFactory.MediaId(book.id, index).toString())
            .setRequestMetadata(
              MediaItem.RequestMetadata
                .Builder()
                .setExtras(Bundle().apply { putParcelableArrayList(FILE_SEGMENTS, resolvedFiles) })
                .build(),
            ).setMediaMetadata(
              MediaMetadata
                .Builder()
                .setAlbumTitle(book.title)
                .setTitle(chapter.title)
                .setArtist(book.title)
                .setIsBrowsable(false)
                .setIsPlayable(true)
                .setArtworkUri(ExternalCoverProvider.bookCoverUri(book.id))
                .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
                .setExtras(Bundle().apply { putLong(CHAPTER_START_MS, (chapter.start * 1000).toLong()) })
                .build(),
            ).setTag(book)
            .build()
        }
      return MediaItemsWithStartPosition(chapterMediaItems, resume.chapterIndex, (resume.chapterOffset * 1000).toLong())
    }
  }
}

internal fun haltPlayback(player: Player) {
  player.stop()
  player.clearMediaItems()
}
