package org.grakovne.lissen.logging

import android.content.Context
import android.net.ConnectivityManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.LissenConfigProvider
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Named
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
  hasCredentials: Boolean = true,
  isDocumentPickerOpen: Boolean = false,
): Boolean =
  activeSyncEnabled &&
    hasDestination &&
    hasCredentials &&
    !isDocumentPickerOpen &&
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
    private val sessionPreferences: SessionPreferences,
    private val configProvider: LissenConfigProvider,
    private val nowMsProvider: () -> Long,
    private val connectivity: NetworkMetering,
    @param:Named("logExportScope") private val scope: CoroutineScope,
  ) : RunningComponent {
    @Volatile
    private var job: Job? = null

    init {
      manager.setOnDocumentPickerOpenedListener(::cancelPendingSync)
    }

    override fun onCreate() {
      runCatching { configProvider.clearTempFiles() }
        .onFailure { Timber.w(it, "Unable to sweep stale config export temp files on startup") }
    }

    fun cancelPendingSync() {
      job?.cancel()
      job = null
    }

    fun onAppForegrounded() {
      cancelPendingSync()
      manager.setDocumentPickerOpen(false)
    }

    fun onAppBackgrounded() {
      val running = job?.isActive == true
      val now = nowMsProvider()
      val folder = preferences.getExportFolder()
      val due =
        shouldSyncActive(
          nowMs = now,
          lastExportAt = preferences.getLastExportAt(),
          hasDestination = folder != null,
          activeSyncEnabled = preferences.isActiveSyncEnabled(),
          isMetered = connectivity.isActiveNetworkMetered(),
          isRunning = running,
          hasCredentials = sessionPreferences.hasCredentials(),
          isDocumentPickerOpen = manager.isDocumentPickerOpen(),
        )
      val targetUri = folder?.uri ?: return
      if (!due) return
      job =
        scope.launch {
          try {
            if (!isSyncStillValid(targetUri)) return@launch
            var skippedBeforeSnapshot = false
            val result =
              manager.export { currentFolder ->
                val valid = currentFolder.uri == targetUri && isSyncStillValid(targetUri)
                if (!valid) skippedBeforeSnapshot = true
                valid
              }
            // neither a manual upload already in flight, a sync aborted due to session/picker/folder
            // invalidation, nor a success (the manager stamps the real completion time) is an attempt:
            // only real failures start the 6 h backoff, so a broken or empty destination cannot become
            // a hot retry loop
            if (!skippedBeforeSnapshot && result != ExportResult.Busy && result !is ExportResult.Success) {
              recordAttempt(targetUri, now)
            }
          } catch (ex: CancellationException) {
            throw ex
          } catch (ex: Exception) {
            // every failed attempt backs off 6 h
            recordAttempt(targetUri, now)
            // an unexpected provider or preferences exception must never crash the app
            Timber.w(ex, "Active sync export failed")
          }
        }
    }

    private fun isSyncStillValid(expectedFolderUri: String): Boolean =
      preferences.isActiveSyncEnabled() &&
        preferences.getExportFolder()?.uri == expectedFolderUri &&
        sessionPreferences.hasCredentials() &&
        !manager.isDocumentPickerOpen()

    private fun recordAttempt(
      targetUri: String,
      now: Long,
    ) {
      runCatching { preferences.recordAttemptIfUriMatches(targetUri, now) }
        .onFailure { Timber.w(it, "Unable to record the active sync attempt") }
    }
  }
