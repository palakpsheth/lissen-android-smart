package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.common.RunningComponent
import org.grakovne.lissen.content.cache.persistent.api.DownloadQueueRepository
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DownloadQueueRecoveryComponent
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val queue: DownloadQueueRepository,
    private val coordinator: DownloadCoordinator,
    private val networkService: NetworkService,
    private val sessionPreferences: SessionPreferences,
  ) : RunningComponent {
    private val isForeground = MutableStateFlow(false)
    private val scope =
      CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
          CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "Download queue recovery failed")
          },
      )

    override fun onCreate() {
      coordinator.seedFromQueueAsync()

      ProcessLifecycleOwner
        .get()
        .lifecycle
        .addObserver(
          LifecycleEventObserver { _, event ->
            when (event) {
              Lifecycle.Event.ON_START -> {
                ContentCachingService.onAppForegrounded()
                isForeground.value = true
              }

              Lifecycle.Event.ON_STOP -> {
                isForeground.value = false
              }

              else -> {}
            }
          },
        )

      scope.launch {
        combine(
          isForeground,
          networkService.networkAvailable,
          sessionPreferences.authenticatedFlow,
        ) { foreground, networkAvailable, authenticated ->
          foreground && networkAvailable && authenticated
        }.distinctUntilChanged()
          .collect { ready ->
            if (ready) {
              recoverQueuedDownloads()
            }
          }
      }
    }

    internal var serviceStarter: () -> Boolean = { ContentCachingService.requestStart(context) }

    internal suspend fun recoverQueuedDownloads() {
      val runnable = queue.recoverOnStart(coordinator.activeItemIds())
      coordinator.syncStatusesFromQueue()
      if (runnable.isNotEmpty() && serviceStarter()) {
        coordinator.startQueued()
      }
    }
  }

@Module
@InstallIn(SingletonComponent::class)
interface DownloadQueueRecoveryModule {
  @Binds
  @IntoSet
  fun bindDownloadQueueRecoveryComponent(component: DownloadQueueRecoveryComponent): RunningComponent
}
