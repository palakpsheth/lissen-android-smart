package org.grakovne.lissen.logging

import android.content.Context
import android.net.ConnectivityManager
import androidx.annotation.VisibleForTesting
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

const val ACTIVE_SYNC_MIN_INTERVAL_MS = 6 * 60 * 60 * 1000L

interface NetworkMetering {
  fun isActiveNetworkMetered(): Boolean
}

class ConnectivityNetworkMetering
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
  ) : NetworkMetering {
    override fun isActiveNetworkMetered(): Boolean =
      runCatching {
        val connectivityManager =
          context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        // unknown connectivity is treated as metered so active sync never spends mobile data
        connectivityManager?.isActiveNetworkMetered ?: true
      }.getOrDefault(true)
  }

fun shouldSyncActive(
  nowMs: Long,
  lastExportAt: Long,
  hasDestination: Boolean,
  activeSyncEnabled: Boolean,
  isMetered: Boolean,
  isRunning: Boolean,
): Boolean =
  activeSyncEnabled &&
    hasDestination &&
    !isMetered &&
    !isRunning &&
    // a clock rollback makes the interval unmeasurable, so retry instead of waiting forever
    (nowMs < lastExportAt || nowMs - lastExportAt >= ACTIVE_SYNC_MIN_INTERVAL_MS)

@Singleton
class LogExportScheduler
  @Inject
  constructor(
    private val manager: LogExportManager,
    private val preferences: DiagnosticsPreferences,
    private val nowMsProvider: () -> Long,
    private val connectivity: NetworkMetering,
  ) : RunningComponent {
    @VisibleForTesting
    internal var scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var job: Job? = null

    override fun onCreate() = Unit

    fun onAppBackgrounded() {
      val running = job?.isActive == true
      if (running) return
      val now = nowMsProvider()
      val due =
        shouldSyncActive(
          nowMs = now,
          lastExportAt = preferences.getLastExportAt(),
          hasDestination = preferences.getExportFolder() != null,
          activeSyncEnabled = preferences.isActiveSyncEnabled(),
          isMetered = connectivity.isActiveNetworkMetered(),
          isRunning = running,
        )
      if (!due) return
      job =
        scope.launch {
          runCatching {
            try {
              manager.export()
            } finally {
              // every attempt backs off 6 h, a broken destination must not become a hot retry loop
              preferences.saveLastExportAt(now)
            }
          }.onFailure { ex ->
            if (ex is CancellationException) throw ex
            // an unexpected provider or preferences exception must never crash the app
            Timber.w(ex, "Active sync export failed")
          }
        }
    }
  }
