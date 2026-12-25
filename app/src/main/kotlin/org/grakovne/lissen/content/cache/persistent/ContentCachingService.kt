package org.grakovne.lissen.content.cache.persistent

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.grakovne.lissen.content.cache.persistent.ContentCachingNotificationService.Companion.NOTIFICATION_ID
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class ContentCachingService : LifecycleService() {
  @Inject
  lateinit var coordinator: DownloadCoordinator

  @Inject
  lateinit var notificationService: ContentCachingNotificationService

  @Volatile
  private var isForegroundActive = false

  override fun onCreate() {
    super.onCreate()
    lifecycleScope.launch {
      coordinator.stateChanges.collect {
        reconcileNotificationAndLifecycle()
      }
    }
  }

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    super.onStartCommand(intent, flags, startId)
    val action = intent?.action
    val itemId = intent?.getStringExtra(EXTRA_ITEM_ID)
    val seriesId = intent?.getStringExtra(EXTRA_SERIES_ID)

    val startsIdle =
      action == null ||
        (
          action == CACHE_ITEM_ACTION &&
            !coordinator.isTransferring() &&
            !coordinator.hasQueuedWork()
        )

    if (!startForegroundWithProgress(minimalOnly = startsIdle)) {
      dataSyncTimeoutExhausted = true
      coordinator.handleForegroundStartDenied()
      return START_NOT_STICKY
    }

    if (startsIdle) {
      isForegroundActive = false
      if (coordinator.hasNotificationWork()) {
        stopForeground(STOP_FOREGROUND_DETACH)
        notificationService.updateCachingNotification(coordinator.notificationItems(), force = true)
      } else {
        stopForeground(STOP_FOREGROUND_REMOVE)
        notificationService.cancel()
      }
      stopSelf()
      return START_NOT_STICKY
    }

    lifecycleScope.launch {
      when (action) {
        CACHE_ITEM_ACTION -> {
          coordinator.startQueued().join()
        }

        ACTION_RESUME_DOWNLOADS -> {
          when {
            itemId != null -> coordinator.resume(itemId)
            seriesId != null -> coordinator.resumeSeries(seriesId)
            else -> coordinator.resumeAll()
          }
        }

        ACTION_RETRY_DOWNLOADS -> {
          when {
            itemId != null -> coordinator.retry(itemId)
            else -> coordinator.retryErrors()
          }
        }

        ACTION_PAUSE_DOWNLOADS -> {
          when {
            itemId != null -> coordinator.pause(itemId)
            seriesId != null -> coordinator.pauseSeries(seriesId)
            else -> coordinator.pauseAll()
          }
        }

        ACTION_DELETE_DOWNLOADS -> {
          when {
            itemId != null -> coordinator.stop(itemId)
            seriesId != null -> coordinator.stopSeries(seriesId)
            else -> coordinator.stopAll()
          }
        }
      }
      reconcileNotificationAndLifecycle()
    }

    return START_NOT_STICKY
  }

  private fun startForegroundWithProgress(minimalOnly: Boolean = false): Boolean {
    val items = coordinator.notificationItems()
    val notification =
      if (minimalOnly || items.isEmpty()) {
        notificationService.buildMinimalForegroundNotification()
      } else {
        notificationService.updateCachingNotification(items, force = true)
      }

    val started =
      attemptForegroundStart("Unable to promote caching service to foreground, keeping queue rows intact") {
        ServiceCompat.startForeground(
          this,
          NOTIFICATION_ID,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
      }
    if (started) {
      isForegroundActive = true
    }
    return started
  }

  private fun reconcileNotificationAndLifecycle() {
    if (coordinator.isTransferring()) {
      notificationService.updateCachingNotification(coordinator.notificationItems())
      return
    }

    if (!isForegroundActive) return
    isForegroundActive = false

    if (coordinator.hasNotificationWork()) {
      stopForeground(STOP_FOREGROUND_DETACH)
      notificationService.updateCachingNotification(coordinator.notificationItems(), force = true)
    } else {
      stopForeground(STOP_FOREGROUND_REMOVE)
      notificationService.cancel()
    }

    stopSelf()
    Timber.d("No active transfers remaining, detaching and stopping foreground service")
  }

  override fun onTimeout(
    startId: Int,
    fgsType: Int,
  ) {
    Timber.w("Time limit for dataSync foreground service exhausted, detaching and pausing active downloads")
    dataSyncTimeoutExhausted = true
    isForegroundActive = false
    stopForeground(STOP_FOREGROUND_DETACH)
    stopSelf()
    coordinator.handleServiceTimeout()
  }

  override fun onDestroy() {
    isForegroundActive = false
    coordinator.handleServiceDestroyed()
    super.onDestroy()
  }

  companion object {
    const val CACHE_ITEM_ACTION = "org.grakovne.lissen.CACHE_ITEM_ACTION"
    const val ACTION_PAUSE_DOWNLOADS = "org.grakovne.lissen.ACTION_PAUSE_DOWNLOADS"
    const val ACTION_RESUME_DOWNLOADS = "org.grakovne.lissen.ACTION_RESUME_DOWNLOADS"
    const val ACTION_DELETE_DOWNLOADS = "org.grakovne.lissen.ACTION_DELETE_DOWNLOADS"
    const val ACTION_RETRY_DOWNLOADS = "org.grakovne.lissen.ACTION_RETRY_DOWNLOADS"
    const val EXTRA_ITEM_ID = "EXTRA_ITEM_ID"
    const val EXTRA_SERIES_ID = "EXTRA_SERIES_ID"

    @Volatile
    internal var dataSyncTimeoutExhausted: Boolean = false

    internal fun onAppForegrounded() {
      dataSyncTimeoutExhausted = false
    }

    internal fun canRequestForegroundStart(isForegroundCheck: () -> Boolean = ::isProcessInForeground): Boolean {
      if (!dataSyncTimeoutExhausted) return true
      if (isForegroundCheck()) {
        dataSyncTimeoutExhausted = false
        return true
      }
      return false
    }

    fun requestStart(
      context: Context,
      intent: Intent =
        Intent(context, ContentCachingService::class.java).apply {
          action = CACHE_ITEM_ACTION
        },
    ): Boolean {
      if (!canRequestForegroundStart()) {
        Timber.w("Skipping caching service start: dataSync foreground quota exhausted while backgrounded")
        return false
      }
      return attemptForegroundStart("Unable to start caching service: foreground start not allowed") {
        context.startForegroundService(intent)
      }
    }

    private inline fun attemptForegroundStart(
      deniedMessage: String,
      block: () -> Unit,
    ): Boolean =
      try {
        block()
        true
      } catch (ex: Exception) {
        when {
          deniedForegroundStart(ex) -> {
            Timber.w(ex, deniedMessage)
            false
          }

          else -> {
            throw ex
          }
        }
      }

    internal fun deniedForegroundStart(ex: Exception): Boolean =
      ex is SecurityException ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ex is ForegroundServiceStartNotAllowedException)

    private fun isProcessInForeground(): Boolean =
      runCatching {
        ProcessLifecycleOwner
          .get()
          .lifecycle
          .currentState
          .isAtLeast(Lifecycle.State.STARTED)
      }.getOrDefault(false)
  }
}
