package org.grakovne.lissen.logging

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.grakovne.lissen.common.RunningComponent
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
interface LogExportModule {
  @Binds
  fun bindExportFileSink(sink: SafExportFileSink): ExportFileSink

  @Binds
  @IntoSet
  fun bindLogExportScheduler(scheduler: LogExportScheduler): RunningComponent
}

@Module
@InstallIn(SingletonComponent::class)
object LogExportProvidersModule {
  @Provides
  @Singleton
  fun provideNowMsProvider(): () -> Long = System::currentTimeMillis

  @Provides
  @Singleton
  fun provideNetworkMetering(
    @ApplicationContext context: Context,
  ): NetworkMetering = ConnectivityNetworkMetering(context)

  @Provides
  @Singleton
  @Named("logExportScope")
  fun provideLogExportScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
}
