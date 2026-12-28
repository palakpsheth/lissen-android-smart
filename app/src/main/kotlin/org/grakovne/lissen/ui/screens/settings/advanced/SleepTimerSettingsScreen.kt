package org.grakovne.lissen.ui.screens.settings.advanced

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.awaitCancellation
import org.grakovne.lissen.R
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.playback.smart.SpeedUnitFormatter
import org.grakovne.lissen.ui.extensions.formatTime
import org.grakovne.lissen.ui.screens.settings.composable.DefaultTimerSettingsComposable
import org.grakovne.lissen.ui.screens.settings.composable.DisableableTimeBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SettingsSectionHeaderComposable
import org.grakovne.lissen.ui.screens.settings.composable.SettingsTopAppBar
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepAmbientTailBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepPermissionPromptEffect
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepResetChimeBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepSignalMultipliersBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTelemetryBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTravelContextBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.SmartSleepTuningBottomSheet
import org.grakovne.lissen.ui.screens.settings.composable.formatMegabytes
import org.grakovne.lissen.ui.screens.settings.composable.formatMinuteOfDay
import org.grakovne.lissen.ui.screens.settings.composable.multiplierSummary
import org.grakovne.lissen.ui.screens.settings.composable.resetChimeSummary
import org.grakovne.lissen.viewmodel.LibrarySettingsViewModel
import org.grakovne.lissen.viewmodel.PlaybackSettingsViewModel
import java.util.Locale
import kotlin.math.roundToInt

private enum class SmartSleepSettingsSheet {
  TUNING,
  MULTIPLIERS,
  AMBIENT_TAIL,
  RESET_CHIME,
  TRAVEL_CONTEXT,
  TELEMETRY,
}

@Composable
fun SleepTimerSettingsScreen(onBack: () -> Unit) {
  val viewModel: PlaybackSettingsViewModel = hiltViewModel()
  val librarySettingsViewModel: LibrarySettingsViewModel = hiltViewModel()
  val libraryType by librarySettingsViewModel.preferredLibraryType.collectAsState()

  SleepTimerSettingsScreenContent(
    viewModel = viewModel,
    libraryType = libraryType,
    onBack = onBack,
  )
}

@Composable
internal fun SleepTimerSettingsScreenContent(
  viewModel: PlaybackSettingsViewModel,
  libraryType: LibraryType,
  onBack: () -> Unit,
) {
  val fade by viewModel.sleepTimerFade.collectAsState()
  val defaultTimerOption by viewModel.defaultTimerOption.collectAsState()
  val settings by viewModel.sleepTimerSettings.collectAsState()
  val learned by viewModel.smartSleepLearnedState.collectAsState()
  val telemetryStats by viewModel.telemetryStats.collectAsState()
  val isOptimizingKnobs by viewModel.isOptimizingKnobs.collectAsState()
  val lastOptimizationStatus by viewModel.lastOptimizationStatus.collectAsState()
  val context = LocalContext.current

  var fadeExpanded by remember { mutableStateOf(false) }
  var maxProjectionExpanded by remember { mutableStateOf(false) }
  var activeSheet by remember { mutableStateOf<SmartSleepSettingsSheet?>(null) }
  var permissionRefreshTick by remember { mutableIntStateOf(0) }

  val resolved = remember(settings, learned) { settings.resolve(learned) }
  val is24Hour = remember(context) { DateFormat.is24HourFormat(context) }
  val locale = Locale.getDefault()

  val hasLocationPermission =
    remember(permissionRefreshTick) { viewModel.hasLocationPermission() }
  val hasActivityRecognitionPermission =
    remember(permissionRefreshTick) { viewModel.hasActivityRecognitionPermission() }

  SmartSleepPermissionPromptEffect(
    trigger = defaultTimerOption == SmartTimerOption || activeSheet == SmartSleepSettingsSheet.TRAVEL_CONTEXT,
    shouldPromptOnce = viewModel::shouldPromptSmartSleepPermissionsOnce,
    onPrompted = viewModel::markSmartSleepPermissionsPromptedOnce,
    onLocationPermissionResult = viewModel::onLocationPermissionResult,
    onPermissionsUpdated = { permissionRefreshTick += 1 },
  )

  val tuningDescription =
    if (settings.scheduleEnabled) {
      stringResource(
        R.string.smart_sleep_tuning_summary_scheduled,
        formatMinuteOfDay(resolved.scheduleStartMinutes, is24Hour),
        formatMinuteOfDay(resolved.scheduleEndMinutes, is24Hour),
        resolved.nightstandBaseMinutes,
      )
    } else {
      stringResource(
        R.string.smart_sleep_tuning_summary_unscheduled,
        resolved.nightstandBaseMinutes,
      )
    }

  val multipliersSummary = remember(settings, learned) { multiplierSummary(settings, learned) }
  val multipliersDescription =
    if (multipliersSummary.learned > 0) {
      stringResource(
        R.string.smart_sleep_multipliers_summary,
        multipliersSummary.learning,
        multipliersSummary.total,
        multipliersSummary.learned,
      )
    } else {
      stringResource(
        R.string.smart_sleep_multipliers_summary_default,
        multipliersSummary.learning,
        multipliersSummary.total,
      )
    }

  val ambientDescription =
    when (settings.ambientSoundMode) {
      AmbientSoundMode.OFF -> {
        stringResource(R.string.smart_sleep_ambient_tail_off)
      }

      AmbientSoundMode.BROWN_NOISE -> {
        stringResource(
          R.string.smart_sleep_ambient_tail_summary,
          stringResource(R.string.ambient_tail_title_brown_noise),
          settings.ambientSoundMinutes,
          (settings.ambientSoundVolume * 100f).roundToInt(),
        )
      }

      AmbientSoundMode.SOFT_RAIN -> {
        stringResource(
          R.string.smart_sleep_ambient_tail_summary,
          stringResource(R.string.ambient_tail_title_soft_rain),
          settings.ambientSoundMinutes,
          (settings.ambientSoundVolume * 100f).roundToInt(),
        )
      }
    }

  val travelSummaryParts =
    buildList {
      if (settings.suppressInAndroidAuto) {
        add(stringResource(R.string.smart_sleep_travel_summary_auto_on))
      }
      if (settings.suppressAboveSpeedEnabled) {
        add(
          stringResource(
            R.string.smart_sleep_travel_summary_speed,
            SpeedUnitFormatter.formatThreshold(resolved.speedThresholdKmh, locale),
          ),
        )
      }
      if (settings.stepDetectorEnabled && hasActivityRecognitionPermission) {
        add(stringResource(R.string.smart_sleep_travel_summary_steps_on))
      }
    }
  val travelDescription =
    if (travelSummaryParts.isEmpty()) {
      stringResource(R.string.smart_sleep_travel_summary_off)
    } else {
      travelSummaryParts.joinToString(" · ")
    }

  val usedMbText = formatMegabytes(telemetryStats.usedBytes)
  val budgetMb =
    (telemetryStats.budgetBytes / BYTES_PER_MB)
      .toInt()
      .coerceAtLeast(SleepTimerSettings.MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB)
  val telemetryDescription =
    if (settings.localTelemetryEnabled) {
      stringResource(
        R.string.smart_sleep_telemetry_summary,
        telemetryStats.sessionCount,
        usedMbText,
        budgetMb,
      )
    } else {
      stringResource(
        R.string.smart_sleep_telemetry_summary_paused,
        telemetryStats.sessionCount,
        usedMbText,
        budgetMb,
      )
    }

  Scaffold(
    topBar = {
      SettingsTopAppBar(
        title = stringResource(R.string.sleep_timer_settings_title),
        onBack = onBack,
      )
    },
    modifier =
      Modifier
        .systemBarsPadding()
        .fillMaxHeight(),
    content = { innerPadding ->
      Column(
        modifier =
          Modifier
            .fillMaxSize()
            .padding(innerPadding)
            .verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.sleep_timer_fade_title),
          description =
            fade
              ?.let { context.resources.getQuantityString(R.plurals.fade_duration_seconds, it, it) }
              ?: stringResource(R.string.sleep_timer_fade_disabled),
          onclick = { fadeExpanded = true },
        )

        DefaultTimerSettingsComposable(viewModel, libraryType)

        SettingsSectionHeaderComposable(
          title = stringResource(R.string.smart_sleep_section_title),
        )

        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.smart_sleep_tuning_title),
          description = tuningDescription,
          onclick = { activeSheet = SmartSleepSettingsSheet.TUNING },
        )

        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.smart_sleep_max_projection_title),
          description =
            if (settings.maxProjectionEnabled) {
              stringResource(R.string.smart_sleep_max_projection_summary, (settings.maxProjectionMinutes * 60).formatTime(false))
            } else {
              stringResource(R.string.smart_sleep_max_projection_off)
            },
          onclick = { maxProjectionExpanded = true },
        )

        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.smart_sleep_multipliers_title),
          description = multipliersDescription,
          onclick = { activeSheet = SmartSleepSettingsSheet.MULTIPLIERS },
        )

        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.smart_sleep_ambient_tail_title),
          description = ambientDescription,
          onclick = { activeSheet = SmartSleepSettingsSheet.AMBIENT_TAIL },
        )

        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.smart_sleep_reset_chime_title),
          description = resetChimeSummary(settings),
          onclick = { activeSheet = SmartSleepSettingsSheet.RESET_CHIME },
        )

        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.smart_sleep_travel_context_title),
          description = travelDescription,
          onclick = { activeSheet = SmartSleepSettingsSheet.TRAVEL_CONTEXT },
        )

        AdvancedSettingsSimpleItemComposable(
          title = stringResource(R.string.smart_sleep_telemetry_title),
          description = telemetryDescription,
          onclick = {
            viewModel.refreshTelemetryStats()
            activeSheet = SmartSleepSettingsSheet.TELEMETRY
          },
        )
      }
    },
  )

  if (maxProjectionExpanded) {
    DisableableTimeBottomSheet(
      title = stringResource(R.string.smart_sleep_max_projection_title),
      seconds = settings.maxProjectionMinutes.takeIf { settings.maxProjectionEnabled },
      maxSeconds = SleepTimerSettings.MAX_MAX_PROJECTION_MINUTES,
      presets = listOf(60, 120, 240, 480),
      secondsLabel = R.plurals.projection_cap_minutes,
      offLabel = R.string.smart_sleep_max_projection_off,
      onDismissRequest = { maxProjectionExpanded = false },
      minSeconds = SleepTimerSettings.MIN_MAX_PROJECTION_MINUTES,
      onUpdate = { viewModel.preferMaxProjection(it) },
    )
  }

  if (fadeExpanded) {
    DisableableTimeBottomSheet(
      title = stringResource(R.string.sleep_timer_fade_title),
      seconds = fade,
      maxSeconds = SleepTimerSettings.MAX_FADE_SECONDS,
      presets = fadeTimePresets,
      secondsLabel = R.plurals.fade_duration_seconds,
      offLabel = R.string.sleep_timer_fade_disabled,
      onDismissRequest = { fadeExpanded = false },
      onUpdate = { viewModel.preferSleepTimerFade(it) },
    )
  }

  when (activeSheet) {
    SmartSleepSettingsSheet.TUNING -> {
      SmartSleepTuningBottomSheet(
        settings = settings,
        learned = learned,
        onScheduleEnabledChange = viewModel::preferScheduleEnabled,
        onShakeToExtendChange = viewModel::preferShakeToExtendInFade,
        onCreateBookmarkChange = viewModel::preferCreateLastAwakeBookmark,
        onUpdateInt = viewModel::updateLearnableInt,
        onUpdateFloat = viewModel::updateLearnableFloat,
        onSetThresholdsLearnEnabled = viewModel::setThresholdsLearnEnabled,
        onResetThreshold = viewModel::resetLearnedThreshold,
        onResetThresholds = viewModel::resetLearnedThresholds,
        onDismissRequest = { activeSheet = null },
      )
    }

    SmartSleepSettingsSheet.MULTIPLIERS -> {
      val liveSignals by viewModel.liveSignals.collectAsState()
      val lifecycle = LocalLifecycleOwner.current.lifecycle
      LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
          viewModel.startLiveSignals()
          try {
            awaitCancellation()
          } finally {
            viewModel.stopLiveSignals()
          }
        }
      }
      SmartSleepSignalMultipliersBottomSheet(
        settings = settings,
        learned = learned,
        liveSignals = liveSignals,
        onSetThresholdEnabled = viewModel::setThresholdEnabled,
        onUpdateFloat = viewModel::updateLearnableFloat,
        onSetThresholdsLearnEnabled = viewModel::setThresholdsLearnEnabled,
        onResetThreshold = viewModel::resetLearnedThreshold,
        onResetThresholds = viewModel::resetLearnedThresholds,
        onDismissRequest = { activeSheet = null },
      )
    }

    SmartSleepSettingsSheet.AMBIENT_TAIL -> {
      SmartSleepAmbientTailBottomSheet(
        settings = settings,
        onModeChange = viewModel::preferAmbientSoundMode,
        onMinutesChange = viewModel::preferAmbientSoundMinutes,
        onVolumeChange = viewModel::preferAmbientSoundVolume,
        onDismissRequest = { activeSheet = null },
      )
    }

    SmartSleepSettingsSheet.RESET_CHIME -> {
      SmartSleepResetChimeBottomSheet(
        settings = settings,
        onEnabledChange = viewModel::preferResetChimeEnabled,
        onSoundChange = viewModel::preferResetChimeSound,
        onVolumeChange = viewModel::preferResetChimeVolume,
        onPreview = viewModel::previewResetChime,
        onStopPreview = viewModel::stopResetChimePreview,
        onDismissRequest = { activeSheet = null },
      )
    }

    SmartSleepSettingsSheet.TRAVEL_CONTEXT -> {
      SmartSleepTravelContextBottomSheet(
        settings = settings,
        learned = learned,
        hasLocationPermission = hasLocationPermission,
        hasActivityRecognitionPermission = hasActivityRecognitionPermission,
        onSuppressInAndroidAutoChange = viewModel::preferSuppressInAndroidAuto,
        onSuppressAboveSpeedChange = viewModel::preferSuppressAboveSpeedEnabled,
        onStepDetectorChange = viewModel::preferStepDetectorEnabled,
        onLocationPermissionResult = viewModel::onLocationPermissionResult,
        onPermissionsUpdated = { permissionRefreshTick += 1 },
        onUpdateFloat = viewModel::updateLearnableFloat,
        onResetThreshold = viewModel::resetLearnedThreshold,
        onDismissRequest = { activeSheet = null },
      )
    }

    SmartSleepSettingsSheet.TELEMETRY -> {
      SmartSleepTelemetryBottomSheet(
        settings = settings,
        stats = telemetryStats,
        isOptimizing = isOptimizingKnobs,
        lastOptimizationStatus = lastOptimizationStatus,
        onLocalTelemetryEnabledChange = viewModel::preferLocalTelemetryEnabled,
        onRawImuEnabledChange = viewModel::preferRawWaveformFlightRecorderEnabled,
        onAutoOptimizeEnabledChange = viewModel::preferAutoReplayOptimizationEnabled,
        onMaxStorageMbChange = viewModel::preferLocalTelemetryMaxStorageMb,
        onOptimizeNow = viewModel::optimizeAllKnobsNow,
        onExportDataset = viewModel::exportLocalTelemetryZip,
        onWipeTelemetry = { viewModel.wipeLocalTelemetry(it) },
        onDismissRequest = { activeSheet = null },
      )
    }

    null -> {}
  }
}

private const val BYTES_PER_MB = 1024L * 1024L
private val fadeTimePresets = listOf(10, 15, 30, 60)
