package org.grakovne.lissen.playback.smart

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import org.grakovne.lissen.common.RunningComponent

@Module
@InstallIn(SingletonComponent::class)
interface SmartSleepTimerModule {
  @Binds
  @IntoSet
  fun bindSmartSleepTimerService(service: SmartSleepTimerService): RunningComponent

  @Binds
  @IntoSet
  fun bindSmartSleepTelemetryRecorder(service: SmartSleepTelemetryRecorder): RunningComponent
}
