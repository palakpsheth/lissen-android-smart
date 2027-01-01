package org.grakovne.lissen.playback.service

import androidx.annotation.OptIn
import androidx.core.os.BundleCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.playback.smart.isAmbientMediaActive
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
@OptIn(UnstableApi::class)
class PlaybackNavigationService
  @Inject
  constructor(
    private val exoPlayer: ExoPlayer,
    private val sharedPreferences: PlaybackPreferences,
    private val mediaProvider: LissenMediaProvider,
    private val playbackSynchronizationService: PlaybackSynchronizationService,
  ) : RunningComponent {
    override fun onCreate() {
      exoPlayer.addListener(
        object : Player.Listener {
          override fun onPlayWhenReadyChanged(
            playWhenReady: Boolean,
            reason: Int,
          ) {
            super.onPlayWhenReadyChanged(playWhenReady, reason)

            if (playWhenReady) {
              if (exoPlayer.isAmbientMediaActive()) {
                exoPlayer.setPlaybackSpeed(1f)
              } else {
                exoPlayer.setPlaybackSpeed(sharedPreferences.getPlaybackSpeed())
              }
            }
          }

          override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
          ) {
            val previousIndex = oldPosition.mediaItemIndex
            val currentIndex = newPosition.mediaItemIndex
            val currentItem =
              exoPlayer
                .currentMediaItem
                ?.localConfiguration
                ?.tag as? DetailedItem

            if (null == currentItem) {
              return
            }

            if (isTrackAvailable(exoPlayer.currentMediaItemIndex)) {
              return
            }

            if (currentIndex != previousIndex) {
              if (exoPlayer.currentMediaItemIndex != currentIndex) {
                return
              }
              val count = exoPlayer.mediaItemCount
              val wrappedForward = count > 2 && previousIndex == count - 1 && currentIndex == 0
              val wrappedBackward = count > 2 && previousIndex == 0 && currentIndex == count - 1
              val direction =
                when {
                  wrappedForward -> Direction.FORWARD
                  wrappedBackward -> Direction.BACKWARD
                  currentIndex > previousIndex -> Direction.FORWARD
                  else -> Direction.BACKWARD
                }

              val nextTrack = findAvailableTrackIndex(currentIndex, direction, exoPlayer)

              val wrapped =
                wrappedForward ||
                  wrappedBackward ||
                  when (direction) {
                    Direction.FORWARD -> nextTrack != null && nextTrack < currentIndex
                    Direction.BACKWARD -> nextTrack != null && nextTrack > currentIndex
                  }

              if (nextTrack == null || wrapped) {
                val canReturnToPrevious =
                  reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION &&
                    previousIndex in 0 until count &&
                    isTrackAvailable(previousIndex)
                if (canReturnToPrevious) {
                  exoPlayer.seekTo(previousIndex, oldPosition.positionMs.coerceAtLeast(0L))
                  exoPlayer.pause()
                } else {
                  playbackSynchronizationService.suspendSyncForExpirySeek()
                  exoPlayer.pause()
                }
              } else if (nextTrack != currentIndex) {
                exoPlayer.seekTo(nextTrack, 0)
              }
            }
          }
        },
      )
    }

    private fun findAvailableTrackIndex(
      startIndex: Int,
      direction: Direction,
      exoPlayer: ExoPlayer,
    ): Int? {
      val count = exoPlayer.mediaItemCount
      if (count == 0) {
        return null
      }

      var index = startIndex
      repeat(count) {
        if (isTrackAvailable(index)) {
          return index
        }

        index =
          when (direction) {
            Direction.FORWARD -> (index + 1) % count
            Direction.BACKWARD -> if (index - 1 < 0) count - 1 else index - 1
          }
      }

      return null
    }

    private fun isTrackAvailable(index: Int): Boolean {
      if (index < 0 || index >= exoPlayer.mediaItemCount) {
        return false
      }

      val mediaItem = exoPlayer.getMediaItemAt(index)

      val bookId =
        LissenMediaSourceFactory.MediaId
          .fromString(mediaItem.mediaId)
          ?.bookId
          ?: return false

      val segments =
        mediaItem
          .requestMetadata
          .extras
          ?.let { BundleCompat.getParcelableArrayList(it, PlaybackService.FILE_SEGMENTS, FileClip::class.java) }
          ?: return false

      if (segments.isEmpty()) {
        return false
      }

      return segments.all { clip ->
        mediaProvider
          .provideFileUri(bookId, clip.fileId)
          .fold(
            onSuccess = { true },
            onFailure = { false },
          )
      }
    }
  }

private enum class Direction {
  FORWARD,
  BACKWARD,
}
