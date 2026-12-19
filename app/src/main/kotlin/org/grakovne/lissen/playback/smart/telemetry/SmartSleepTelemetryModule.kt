package org.grakovne.lissen.playback.smart.telemetry

import android.content.Context
import android.os.StatFs
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SmartSleepTelemetryModule {
  private const val TELEMETRY_DIR_NAME = "smart_sleep_telemetry"
  private const val DIAGNOSTICS_DIR_NAME = "diagnostics"

  @Provides
  @Singleton
  @Named("smartSleepTelemetryDir")
  fun provideSmartSleepTelemetryDir(
    @ApplicationContext context: Context,
  ): File = File(context.noBackupFilesDir, TELEMETRY_DIR_NAME).apply { mkdirs() }

  @Provides
  @Singleton
  @Named("diagnosticsCacheDir")
  fun provideDiagnosticsCacheDir(
    @ApplicationContext context: Context,
  ): File = File(context.cacheDir, DIAGNOSTICS_DIR_NAME).apply { mkdirs() }

  @Provides
  @Singleton
  @Named("telemetryFreeBytesProvider")
  fun provideTelemetryFreeBytesProvider(
    @Named("smartSleepTelemetryDir") telemetryDir: File,
  ): () -> Long =
    {
      runCatching {
        if (!telemetryDir.exists()) {
          telemetryDir.mkdirs()
        }
        val probePath =
          telemetryDir.takeIf { it.exists() }?.path
            ?: telemetryDir.parentFile?.path
            ?: telemetryDir.path
        StatFs(probePath).availableBytes
      }.getOrDefault(0L)
    }
}
