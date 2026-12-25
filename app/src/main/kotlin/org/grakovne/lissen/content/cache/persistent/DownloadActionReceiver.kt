package org.grakovne.lissen.content.cache.persistent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class DownloadActionReceiver : BroadcastReceiver() {
  @Inject
  lateinit var coordinator: DownloadCoordinator

  @Inject
  lateinit var notificationService: ContentCachingNotificationService

  override fun onReceive(
    context: Context,
    intent: Intent?,
  ) {
    val action = intent?.action ?: return
    val itemId = intent.getStringExtra(ContentCachingService.EXTRA_ITEM_ID)
    val seriesId = intent.getStringExtra(ContentCachingService.EXTRA_SERIES_ID)
    val pendingResult = goAsync()

    coordinator.scope.launch {
      try {
        when (action) {
          ContentCachingService.ACTION_PAUSE_DOWNLOADS -> {
            when {
              itemId != null -> coordinator.pause(itemId)
              seriesId != null -> coordinator.pauseSeries(seriesId)
              else -> coordinator.pauseAll()
            }
            refreshDetachedNotification()
          }

          ContentCachingService.ACTION_DELETE_DOWNLOADS -> {
            when {
              itemId != null -> coordinator.stop(itemId)
              seriesId != null -> coordinator.stopSeries(seriesId)
              else -> coordinator.stopAll()
            }
            refreshDetachedNotification()
          }

          ContentCachingService.ACTION_RESUME_DOWNLOADS -> {
            when {
              itemId != null -> coordinator.resume(itemId)
              seriesId != null -> coordinator.resumeSeries(seriesId)
              else -> coordinator.resumeAll()
            }
          }

          ContentCachingService.ACTION_RETRY_DOWNLOADS -> {
            when {
              itemId != null -> coordinator.retry(itemId)
              else -> coordinator.retryErrors()
            }
          }

          else -> {
            Timber.w("Unhandled download action broadcast: $action")
          }
        }
      } finally {
        pendingResult.finish()
      }
    }
  }

  private fun refreshDetachedNotification() {
    if (!coordinator.hasNotificationWork()) {
      notificationService.cancel()
    } else {
      notificationService.updateCachingNotification(coordinator.notificationItems(), force = true)
    }
  }
}
