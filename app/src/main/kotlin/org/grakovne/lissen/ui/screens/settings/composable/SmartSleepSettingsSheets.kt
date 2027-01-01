package org.grakovne.lissen.ui.screens.settings.composable

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateFormat
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.DoNotDisturb
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.NotificationsNone
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.grakovne.lissen.R
import org.grakovne.lissen.common.shareFile
import org.grakovne.lissen.common.withHaptic
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.TelemetryStorageStats
import org.grakovne.lissen.playback.smart.SmartSleepSignalSnapshot
import org.grakovne.lissen.playback.smart.SpeedUnit
import org.grakovne.lissen.playback.smart.SpeedUnitFormatter
import org.grakovne.lissen.ui.components.LissenModalBottomSheet
import org.grakovne.lissen.ui.components.LissenToggle
import org.grakovne.lissen.ui.components.SettingsOptionRow
import org.grakovne.lissen.ui.components.slider.CommonSlider
import org.grakovne.lissen.viewmodel.SmartSleepOptimizationStatus
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun SmartSleepPermissionPromptEffect(
  trigger: Boolean,
  shouldPromptOnce: () -> Boolean,
  onPrompted: () -> Unit,
  onLocationPermissionResult: (Boolean) -> Unit = {},
  onPermissionsUpdated: () -> Unit = {},
) {
  val context = LocalContext.current
  val latestShouldPromptOnce by rememberUpdatedState(shouldPromptOnce)
  val latestOnPrompted by rememberUpdatedState(onPrompted)
  val latestOnLocationResult by rememberUpdatedState(onLocationPermissionResult)
  val latestOnPermissionsUpdated by rememberUpdatedState(onPermissionsUpdated)

  val launcher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
      val locationRequested =
        results.containsKey(Manifest.permission.ACCESS_FINE_LOCATION) ||
          results.containsKey(Manifest.permission.ACCESS_COARSE_LOCATION)
      if (locationRequested) {
        val granted =
          results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        latestOnLocationResult(granted)
      }
      latestOnPermissionsUpdated()
    }

  LaunchedEffect(trigger) {
    if (!trigger) return@LaunchedEffect
    if (!latestShouldPromptOnce()) return@LaunchedEffect
    val missing = missingSmartSleepPermissions(context)
    latestOnPrompted()
    if (missing.isNotEmpty()) {
      launcher.launch(missing.toTypedArray())
    }
  }
}

internal fun missingSmartSleepPermissions(context: Context): List<String> =
  buildList {
    val hasFine =
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val hasCoarse =
      ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    if (!hasFine && !hasCoarse) {
      add(Manifest.permission.ACCESS_FINE_LOCATION)
      add(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val hasActivity =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
          PackageManager.PERMISSION_GRANTED
      if (!hasActivity) {
        add(Manifest.permission.ACTIVITY_RECOGNITION)
      }
    }
  }

@Composable
fun LearnableThresholdControlComposable(
  label: String,
  manualStep: Int,
  stepRange: IntRange,
  learnEnabled: Boolean,
  manualFormatted: String,
  learnedFormatted: String?,
  signalEnabled: Boolean? = null,
  onSignalEnabledChange: ((Boolean) -> Unit)? = null,
  liveReading: LiveSignalReading? = null,
  formatStep: (Int) -> String,
  formatTick: (Int) -> Any = formatStep,
  labeledIndexes: List<Int> = emptyList(),
  onManualStepChange: (Int) -> Unit,
  onLearnEnabledChange: (Boolean) -> Unit,
  onResetLearned: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val latestManualStep by rememberUpdatedState(manualStep.coerceIn(stepRange))
  val latestOnManualStepChange by rememberUpdatedState(onManualStepChange)

  Surface(
    shape = RoundedCornerShape(12.dp),
    color = colorScheme.surfaceContainerLow,
    modifier =
      modifier
        .fillMaxWidth()
        .padding(vertical = 4.dp),
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
      LearnableControlHeader(
        label = label,
        learnEnabled = learnEnabled,
        manualFormatted = manualFormatted,
        learnedFormatted = learnedFormatted,
        signalEnabled = signalEnabled,
        onSignalEnabledChange = onSignalEnabledChange,
        liveReading = liveReading,
        onLearnEnabledChange = onLearnEnabledChange,
        onResetLearned = onResetLearned,
      )

      Spacer(modifier = Modifier.height(6.dp))

      CommonSlider(
        internalValue = manualStep.coerceIn(stepRange),
        range = stepRange,
        formatHeader = { formatStep(it.roundToInt().coerceIn(stepRange)) },
        formatIndex = formatTick,
        labeledIndexes = labeledIndexes,
        modifier = Modifier.fillMaxWidth(),
        onUpdate = { sliderValue ->
          val nextStep = sliderValue.roundToInt().coerceIn(stepRange)
          if (nextStep != latestManualStep) {
            latestOnManualStepChange(nextStep)
          }
        },
      )
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LearnableTimeThresholdControlComposable(
  label: String,
  manualMinutes: Int,
  learnedMinutes: Int?,
  learnEnabled: Boolean,
  onManualMinutesChange: (Int) -> Unit,
  onLearnEnabledChange: (Boolean) -> Unit,
  onResetLearned: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val is24Hour = remember(context) { DateFormat.is24HourFormat(context) }
  var pickerOpen by remember { mutableStateOf(false) }

  val manualFormatted = formatMinuteOfDay(manualMinutes, is24Hour)
  val learnedFormatted = learnedMinutes?.let { formatMinuteOfDay(it, is24Hour) }

  Surface(
    shape = RoundedCornerShape(12.dp),
    color = colorScheme.surfaceContainerLow,
    modifier =
      modifier
        .fillMaxWidth()
        .padding(vertical = 4.dp),
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
      LearnableControlHeader(
        label = label,
        learnEnabled = learnEnabled,
        manualFormatted = manualFormatted,
        learnedFormatted = learnedFormatted,
        onLearnEnabledChange = onLearnEnabledChange,
        onResetLearned = onResetLearned,
      )

      Spacer(modifier = Modifier.height(8.dp))

      FilledTonalButton(
        onClick = { pickerOpen = true },
        modifier = Modifier.fillMaxWidth(),
      ) {
        Icon(
          imageVector = Icons.Outlined.Schedule,
          contentDescription = null,
          modifier = Modifier.size(18.dp),
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = manualFormatted)
      }
    }
  }

  if (pickerOpen) {
    val cleanMinutes = manualMinutes.coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY)
    val pickerState =
      rememberTimePickerState(
        initialHour = cleanMinutes / 60,
        initialMinute = cleanMinutes % 60,
        is24Hour = is24Hour,
      )
    AlertDialog(
      onDismissRequest = { pickerOpen = false },
      title = { Text(text = label) },
      text = { TimePicker(state = pickerState) },
      confirmButton = {
        TextButton(
          onClick = {
            onManualMinutesChange(pickerState.hour * 60 + pickerState.minute)
            pickerOpen = false
          },
        ) {
          Text(text = stringResource(R.string.smart_sleep_time_picker_confirm))
        }
      },
      dismissButton = {
        TextButton(onClick = { pickerOpen = false }) {
          Text(text = stringResource(R.string.smart_sleep_time_picker_cancel))
        }
      },
    )
  }
}

@Composable
private fun LearnableControlHeader(
  label: String,
  learnEnabled: Boolean,
  manualFormatted: String,
  learnedFormatted: String?,
  onLearnEnabledChange: (Boolean) -> Unit,
  onResetLearned: () -> Unit,
  signalEnabled: Boolean? = null,
  onSignalEnabledChange: ((Boolean) -> Unit)? = null,
  liveReading: LiveSignalReading? = null,
) {
  val statusText =
    when {
      signalEnabled == false -> {
        stringResource(R.string.smart_sleep_signal_off_status, manualFormatted)
      }

      learnedFormatted != null && learnEnabled -> {
        stringResource(R.string.smart_sleep_learned_status, learnedFormatted, manualFormatted)
      }

      learnedFormatted != null -> {
        stringResource(R.string.smart_sleep_learned_status_paused, learnedFormatted, manualFormatted)
      }

      learnEnabled -> {
        stringResource(R.string.smart_sleep_manual_status_learning, manualFormatted)
      }

      else -> {
        stringResource(R.string.smart_sleep_manual_status_fixed, manualFormatted)
      }
    }

  val stackControls = LocalDensity.current.fontScale >= 1.3f && signalEnabled != null && onSignalEnabledChange != null
  if (stackControls) {
    Column(modifier = Modifier.fillMaxWidth()) {
      Text(
        text = label,
        style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
        color = colorScheme.onSurface,
      )
      Text(
        text = statusText,
        style = typography.bodySmall,
        color = colorScheme.onSurfaceVariant,
      )
      if (liveReading != null) {
        Text(
          text =
            stringResource(
              R.string.smart_sleep_live_prefix,
              liveReading.labelRes?.let { stringResource(it) }
                ?: liveReading.value
                ?: stringResource(R.string.smart_sleep_live_unavailable),
            ),
          style = typography.bodySmall,
          color = colorScheme.onSurfaceVariant,
        )
      }
      Spacer(modifier = Modifier.height(6.dp))
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        if (learnedFormatted != null) {
          IconButton(onClick = onResetLearned) {
            Icon(
              imageVector = Icons.Outlined.RestartAlt,
              contentDescription = stringResource(R.string.smart_sleep_reset_learned_a11y, label),
              tint = colorScheme.primary,
            )
          }
        }
        LearnableToggle(
          label = stringResource(R.string.smart_sleep_signal_toggle_label),
          checked = signalEnabled,
          onCheckedChange = onSignalEnabledChange,
        )
        LearnableToggle(
          label = stringResource(R.string.smart_sleep_learn_toggle_label),
          checked = learnEnabled,
          enabled = signalEnabled != false,
          onCheckedChange = onLearnEnabledChange,
        )
      }
    }
    return
  }

  Row(
    modifier = Modifier.fillMaxWidth(),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(modifier = Modifier.weight(1f)) {
      Text(
        text = label,
        style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
        color = colorScheme.onSurface,
      )
      Text(
        text = statusText,
        style = typography.bodySmall,
        color = colorScheme.onSurfaceVariant,
      )
      if (liveReading != null) {
        Text(
          text =
            stringResource(
              R.string.smart_sleep_live_prefix,
              liveReading.labelRes?.let { stringResource(it) }
                ?: liveReading.value
                ?: stringResource(R.string.smart_sleep_live_unavailable),
            ),
          style = typography.bodySmall,
          color = colorScheme.onSurfaceVariant,
        )
      }
    }

    Spacer(modifier = Modifier.width(8.dp))

    if (learnedFormatted != null) {
      IconButton(onClick = onResetLearned) {
        Icon(
          imageVector = Icons.Outlined.RestartAlt,
          contentDescription = stringResource(R.string.smart_sleep_reset_learned_a11y, label),
          tint = colorScheme.primary,
        )
      }
    }

    if (signalEnabled != null && onSignalEnabledChange != null) {
      LearnableToggle(
        label = stringResource(R.string.smart_sleep_signal_toggle_label),
        checked = signalEnabled,
        onCheckedChange = onSignalEnabledChange,
      )
      Spacer(modifier = Modifier.width(12.dp))
    }

    LearnableToggle(
      label = stringResource(R.string.smart_sleep_learn_toggle_label),
      checked = learnEnabled,
      enabled = signalEnabled != false,
      onCheckedChange = onLearnEnabledChange,
    )
  }
}

@Composable
private fun LearnableToggle(
  label: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  enabled: Boolean = true,
) {
  val view = LocalView.current

  Column(
    modifier =
      Modifier
        .minimumInteractiveComponentSize()
        .toggleable(
          value = checked,
          enabled = enabled,
          role = Role.Switch,
          onValueChange = { withHaptic(view) { onCheckedChange(it) } },
        ),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    Text(
      text = label,
      style = typography.labelSmall,
      color = colorScheme.onSurfaceVariant,
    )
    LissenToggle(
      checked = checked,
      enabled = enabled,
    )
  }
}

@Composable
private fun LearnableBulkActionsHeader(
  title: String,
  onLearnAll: () -> Unit,
  onManualAll: () -> Unit,
  onResetLearned: () -> Unit,
) {
  var confirmResetOpen by remember { mutableStateOf(false) }

  Text(
    text = title,
    style = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
    modifier = Modifier.padding(bottom = 8.dp),
  )

  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .padding(bottom = 12.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    FilledTonalButton(
      onClick = onLearnAll,
      contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
      modifier = Modifier.weight(1f),
    ) {
      Text(
        text = stringResource(R.string.smart_sleep_learn_all),
        style = typography.labelMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    OutlinedButton(
      onClick = onManualAll,
      contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
      modifier = Modifier.weight(1f),
    ) {
      Text(
        text = stringResource(R.string.smart_sleep_manual_all),
        style = typography.labelMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    OutlinedButton(
      onClick = { confirmResetOpen = true },
      contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
      modifier = Modifier.weight(1f),
    ) {
      Text(
        text = stringResource(R.string.smart_sleep_reset_learned),
        style = typography.labelMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }

  if (confirmResetOpen) {
    AlertDialog(
      onDismissRequest = { confirmResetOpen = false },
      title = { Text(text = stringResource(R.string.smart_sleep_reset_learned_confirm_title)) },
      text = { Text(text = stringResource(R.string.smart_sleep_reset_learned_confirm_message, title)) },
      confirmButton = {
        TextButton(
          onClick = {
            confirmResetOpen = false
            onResetLearned()
          },
        ) {
          Text(
            text = stringResource(R.string.smart_sleep_reset_learned_confirm_button),
            color = colorScheme.error,
          )
        }
      },
      dismissButton = {
        TextButton(onClick = { confirmResetOpen = false }) {
          Text(text = stringResource(R.string.smart_sleep_telemetry_cancel_button))
        }
      },
    )
  }
}

@Composable
fun SmartSleepTuningBottomSheet(
  settings: SleepTimerSettings,
  learned: SmartSleepLearnedState,
  onScheduleEnabledChange: (Boolean) -> Unit,
  onShakeToExtendChange: (Boolean) -> Unit,
  onCreateBookmarkChange: (Boolean) -> Unit,
  onUpdateInt: (SmartSleepThresholdKey, Int?, Boolean?) -> Unit,
  onUpdateFloat: (SmartSleepThresholdKey, Float?, Boolean?) -> Unit,
  onSetThresholdsLearnEnabled: (Set<SmartSleepThresholdKey>, Boolean) -> Unit,
  onResetThreshold: (SmartSleepThresholdKey) -> Unit,
  onResetThresholds: (Set<SmartSleepThresholdKey>) -> Unit,
  onDismissRequest: () -> Unit,
) {
  LissenModalBottomSheet(
    containerColor = colorScheme.background,
    onDismissRequest = onDismissRequest,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(bottom = 24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        LearnableBulkActionsHeader(
          title = stringResource(R.string.smart_sleep_tuning_title),
          onLearnAll = { onSetThresholdsLearnEnabled(TUNING_THRESHOLD_KEYS, true) },
          onManualAll = { onSetThresholdsLearnEnabled(TUNING_THRESHOLD_KEYS, false) },
          onResetLearned = { onResetThresholds(TUNING_THRESHOLD_KEYS) },
        )
      }

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_schedule_enabled_title),
        description = stringResource(R.string.smart_sleep_schedule_enabled_description),
        initialState = settings.scheduleEnabled,
        onCheckedChange = onScheduleEnabledChange,
      )

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_shake_extend_title),
        description = stringResource(R.string.smart_sleep_shake_extend_description),
        initialState = settings.shakeToExtendInFade,
        onCheckedChange = onShakeToExtendChange,
      )

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_bookmark_title),
        description = stringResource(R.string.smart_sleep_bookmark_description),
        initialState = settings.createLastAwakeBookmark,
        onCheckedChange = onCreateBookmarkChange,
      )

      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        LearnableTimeThresholdControlComposable(
          label = stringResource(R.string.smart_sleep_knob_schedule_start),
          manualMinutes = settings.scheduleStartMinutes.manualValue,
          learnedMinutes = learned.scheduleStartMinutes,
          learnEnabled = settings.scheduleStartMinutes.learnEnabled,
          onManualMinutesChange = { onUpdateInt(SmartSleepThresholdKey.SCHEDULE_START_MINUTES, it, null) },
          onLearnEnabledChange = { onUpdateInt(SmartSleepThresholdKey.SCHEDULE_START_MINUTES, null, it) },
          onResetLearned = { onResetThreshold(SmartSleepThresholdKey.SCHEDULE_START_MINUTES) },
        )

        LearnableTimeThresholdControlComposable(
          label = stringResource(R.string.smart_sleep_knob_schedule_end),
          manualMinutes = settings.scheduleEndMinutes.manualValue,
          learnedMinutes = learned.scheduleEndMinutes,
          learnEnabled = settings.scheduleEndMinutes.learnEnabled,
          onManualMinutesChange = { onUpdateInt(SmartSleepThresholdKey.SCHEDULE_END_MINUTES, it, null) },
          onLearnEnabledChange = { onUpdateInt(SmartSleepThresholdKey.SCHEDULE_END_MINUTES, null, it) },
          onResetLearned = { onResetThreshold(SmartSleepThresholdKey.SCHEDULE_END_MINUTES) },
        )

        IntKnobCard(
          label = stringResource(R.string.smart_sleep_knob_nightstand_base),
          key = SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES,
          param = settings.nightstandBaseMinutes,
          learnedValue = learned.nightstandBaseMinutes,
          range = SleepTimerSettings.MIN_NIGHTSTAND_BASE_MINUTES..SleepTimerSettings.MAX_NIGHTSTAND_BASE_MINUTES,
          unitSuffix = "min",
          onUpdateInt = onUpdateInt,
          onResetThreshold = onResetThreshold,
        )

        IntKnobCard(
          label = stringResource(R.string.smart_sleep_knob_mattress_stillness),
          key = SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES,
          param = settings.mattressStillnessMinutes,
          learnedValue = learned.mattressStillnessMinutes,
          range = SleepTimerSettings.MIN_MATTRESS_STILLNESS_MINUTES..SleepTimerSettings.MAX_MATTRESS_STILLNESS_MINUTES,
          unitSuffix = "min",
          onUpdateInt = onUpdateInt,
          onResetThreshold = onResetThreshold,
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_mattress_toss),
          key = SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2,
          param = settings.mattressTossThresholdMs2,
          learnedValue = learned.mattressTossThresholdMs2,
          min = SleepTimerSettings.MIN_MATTRESS_TOSS_THRESHOLD_MS2,
          max = SleepTimerSettings.MAX_MATTRESS_TOSS_THRESHOLD_MS2,
          step = 0.02f,
          formatValue = { String.format(Locale.US, "%.2f m/s²", it) },
          formatTick = { String.format(Locale.US, "%.2f", it) },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_handheld_tremor),
          key = SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2,
          param = settings.handheldTremorRmsMs2,
          learnedValue = learned.handheldTremorRmsMs2,
          min = SleepTimerSettings.MIN_HANDHELD_TREMOR_RMS_MS2,
          max = SleepTimerSettings.MAX_HANDHELD_TREMOR_RMS_MS2,
          step = 0.05f,
          formatValue = { String.format(Locale.US, "%.2f m/s²", it) },
          formatTick = { String.format(Locale.US, "%.2f", it) },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_gyro_handheld),
          key = SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S,
          param = settings.gyroHandheldThresholdRadS,
          learnedValue = learned.gyroHandheldThresholdRadS,
          min = SleepTimerSettings.MIN_GYRO_HANDHELD_THRESHOLD_RAD_S,
          max = SleepTimerSettings.MAX_GYRO_HANDHELD_THRESHOLD_RAD_S,
          step = 0.01f,
          formatValue = { String.format(Locale.US, "%.2f rad/s", it) },
          formatTick = { String.format(Locale.US, "%.2f", it) },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_dark_lux),
          key = SmartSleepThresholdKey.DARK_LUX_THRESHOLD,
          param = settings.darkLuxThreshold,
          learnedValue = learned.darkLuxThreshold,
          min = SleepTimerSettings.MIN_DARK_LUX_THRESHOLD,
          max = SleepTimerSettings.MAX_DARK_LUX_THRESHOLD,
          step = 0.5f,
          formatValue = { String.format(Locale.US, "%.1f lux", it) },
          formatTick = { String.format(Locale.US, "%.0f", it) },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_bright_lux),
          key = SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD,
          param = settings.brightLuxThreshold,
          learnedValue = learned.brightLuxThreshold,
          min = SleepTimerSettings.MIN_BRIGHT_LUX_THRESHOLD,
          max = SleepTimerSettings.MAX_BRIGHT_LUX_THRESHOLD,
          step = 2.0f,
          formatValue = { "${it.roundToInt()} lux" },
          formatTick = { "${it.roundToInt()}" },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )

        SteppedIntKnobCard(
          label = stringResource(R.string.smart_sleep_knob_canary_fade),
          key = SmartSleepThresholdKey.CANARY_FADE_SECONDS,
          param = settings.canaryFadeSeconds,
          learnedValue = learned.canaryFadeSeconds,
          min = SleepTimerSettings.MIN_CANARY_FADE_SECONDS,
          max = SleepTimerSettings.MAX_CANARY_FADE_SECONDS,
          stepSize = 5,
          unitSuffix = "s",
          onUpdateInt = onUpdateInt,
          onResetThreshold = onResetThreshold,
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_shake_threshold),
          key = SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2,
          param = settings.shakeThresholdMs2,
          learnedValue = learned.shakeThresholdMs2,
          min = SleepTimerSettings.MIN_SHAKE_THRESHOLD_MS2,
          max = SleepTimerSettings.MAX_SHAKE_THRESHOLD_MS2,
          step = 0.5f,
          formatValue = { String.format(Locale.US, "%.1f m/s²", it) },
          formatTick = { String.format(Locale.US, "%.1f", it) },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )

        IntKnobCard(
          label = stringResource(R.string.smart_sleep_knob_extra_rewind),
          key = SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES,
          param = settings.extraPreFadeRewindMinutes,
          learnedValue = learned.extraPreFadeRewindMinutes,
          range = SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES..SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
          unitSuffix = "min",
          onUpdateInt = onUpdateInt,
          onResetThreshold = onResetThreshold,
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_quiet_volume),
          key = SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD,
          param = settings.quietVolumeThreshold,
          learnedValue = learned.quietVolumeThreshold,
          min = SleepTimerSettings.MIN_QUIET_VOLUME_THRESHOLD,
          max = SleepTimerSettings.MAX_QUIET_VOLUME_THRESHOLD,
          step = 0.05f,
          formatValue = { "${(it * 100f).roundToInt()}%" },
          formatTick = { "${(it * 100f).roundToInt()}%" },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_dim_screen),
          key = SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD,
          param = settings.dimScreenThreshold,
          learnedValue = learned.dimScreenThreshold,
          min = SleepTimerSettings.MIN_DIM_SCREEN_THRESHOLD,
          max = SleepTimerSettings.MAX_DIM_SCREEN_THRESHOLD,
          step = 0.02f,
          formatValue = { "${(it * 100f).roundToInt()}%" },
          formatTick = { "${(it * 100f).roundToInt()}%" },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )

        IntKnobCard(
          label = stringResource(R.string.smart_sleep_knob_alarm_proximity),
          key = SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS,
          param = settings.alarmProximityMaxHours,
          learnedValue = learned.alarmProximityMaxHours,
          range = SleepTimerSettings.MIN_ALARM_PROXIMITY_MAX_HOURS..SleepTimerSettings.MAX_ALARM_PROXIMITY_MAX_HOURS,
          unitSuffix = "h",
          onUpdateInt = onUpdateInt,
          onResetThreshold = onResetThreshold,
        )

        IntKnobCard(
          label = stringResource(R.string.smart_sleep_knob_lock_ramp),
          key = SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES,
          param = settings.lockDurationRampMinutes,
          learnedValue = learned.lockDurationRampMinutes,
          range = SleepTimerSettings.MIN_LOCK_DURATION_RAMP_MINUTES..SleepTimerSettings.MAX_LOCK_DURATION_RAMP_MINUTES,
          unitSuffix = "min",
          onUpdateInt = onUpdateInt,
          onResetThreshold = onResetThreshold,
        )
      }
    }
  }
}

@Composable
fun SmartSleepSignalMultipliersBottomSheet(
  settings: SleepTimerSettings,
  learned: SmartSleepLearnedState,
  onUpdateFloat: (SmartSleepThresholdKey, Float?, Boolean?) -> Unit,
  onSetThresholdsLearnEnabled: (Set<SmartSleepThresholdKey>, Boolean) -> Unit,
  onResetThreshold: (SmartSleepThresholdKey) -> Unit,
  onResetThresholds: (Set<SmartSleepThresholdKey>) -> Unit,
  onDismissRequest: () -> Unit,
  liveSignals: SmartSleepSignalSnapshot? = null,
  onSetThresholdEnabled: (SmartSleepThresholdKey, Boolean) -> Unit = { _, _ -> },
) {
  LissenModalBottomSheet(
    containerColor = colorScheme.background,
    onDismissRequest = onDismissRequest,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(horizontal = 16.dp)
          .padding(bottom = 24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      LearnableBulkActionsHeader(
        title = stringResource(R.string.smart_sleep_multipliers_title),
        onLearnAll = { onSetThresholdsLearnEnabled(MULTIPLIER_THRESHOLD_KEYS, true) },
        onManualAll = { onSetThresholdsLearnEnabled(MULTIPLIER_THRESHOLD_KEYS, false) },
        onResetLearned = { onResetThresholds(MULTIPLIER_THRESHOLD_KEYS) },
      )

      MULTIPLIER_DESCRIPTORS.forEach { descriptor ->
        MultiplierCard(
          descriptor = descriptor,
          settings = settings,
          learned = learned,
          liveReading = liveSignals?.let { liveSignalReading(descriptor.key, it) },
          onUpdateFloat = onUpdateFloat,
          onSetThresholdEnabled = onSetThresholdEnabled,
          onResetThreshold = onResetThreshold,
        )
      }
    }
  }
}

@Composable
fun SmartSleepAmbientTailBottomSheet(
  settings: SleepTimerSettings,
  onModeChange: (AmbientSoundMode) -> Unit,
  onMinutesChange: (Int) -> Unit,
  onVolumeChange: (Float) -> Unit,
  onDismissRequest: () -> Unit,
) {
  val latestMinutes by rememberUpdatedState(settings.ambientSoundMinutes)
  val latestVolumePercent by rememberUpdatedState((settings.ambientSoundVolume * 100f).roundToInt().coerceIn(5, 50))
  val latestOnMinutesChange by rememberUpdatedState(onMinutesChange)
  val latestOnVolumeChange by rememberUpdatedState(onVolumeChange)

  LissenModalBottomSheet(
    containerColor = colorScheme.background,
    onDismissRequest = onDismissRequest,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(bottom = 24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Text(
        text = stringResource(R.string.smart_sleep_ambient_tail_title),
        style = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
      )

      SettingsOptionRow(
        title = stringResource(R.string.smart_sleep_ambient_tail_off),
        icon = Icons.Outlined.DoNotDisturb,
        selected = settings.ambientSoundMode == AmbientSoundMode.OFF,
        trailing = Icons.Outlined.Check,
        onClick = { onModeChange(AmbientSoundMode.OFF) },
      )

      SettingsOptionRow(
        title = stringResource(R.string.ambient_tail_title_brown_noise),
        icon = Icons.Outlined.GraphicEq,
        selected = settings.ambientSoundMode == AmbientSoundMode.BROWN_NOISE,
        trailing = Icons.Outlined.Check,
        onClick = { onModeChange(AmbientSoundMode.BROWN_NOISE) },
      )

      SettingsOptionRow(
        title = stringResource(R.string.ambient_tail_title_soft_rain),
        icon = Icons.Outlined.WaterDrop,
        selected = settings.ambientSoundMode == AmbientSoundMode.SOFT_RAIN,
        trailing = Icons.Outlined.Check,
        onClick = { onModeChange(AmbientSoundMode.SOFT_RAIN) },
      )

      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Text(
          text = stringResource(R.string.smart_sleep_ambient_duration_title),
          style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(top = 4.dp),
        )

        CommonSlider(
          internalValue =
            settings.ambientSoundMinutes.coerceIn(
              SleepTimerSettings.MIN_AMBIENT_SOUND_MINUTES,
              SleepTimerSettings.MAX_AMBIENT_SOUND_MINUTES,
            ),
          range = SleepTimerSettings.MIN_AMBIENT_SOUND_MINUTES..SleepTimerSettings.MAX_AMBIENT_SOUND_MINUTES,
          formatHeader = { "${it.roundToInt()} min" },
          formatIndex = { it },
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(vertical = 8.dp),
          onUpdate = { value ->
            val next =
              value.roundToInt().coerceIn(
                SleepTimerSettings.MIN_AMBIENT_SOUND_MINUTES,
                SleepTimerSettings.MAX_AMBIENT_SOUND_MINUTES,
              )
            if (next != latestMinutes) {
              latestOnMinutesChange(next)
            }
          },
        )

        Text(
          text = stringResource(R.string.smart_sleep_ambient_volume_title),
          style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(top = 8.dp),
        )

        CommonSlider(
          internalValue = latestVolumePercent,
          range = 5..50,
          formatHeader = { "${it.roundToInt().coerceIn(5, 50)}%" },
          formatIndex = { "$it%" },
          labeledIndexes = (5..50 step 5).toList(),
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(vertical = 8.dp),
          onUpdate = { value ->
            val nextPercent = value.roundToInt().coerceIn(5, 50)
            if (nextPercent != latestVolumePercent) {
              latestOnVolumeChange(nextPercent / 100f)
            }
          },
        )
      }
    }
  }
}

@Composable
fun resetChimeSummary(settings: SleepTimerSettings): String {
  if (!settings.resetChimeEnabled) {
    return stringResource(R.string.smart_sleep_reset_chime_off)
  }
  val styleLabel =
    when (settings.resetChimeSound) {
      ResetChimeSound.SOFT_CHIME -> stringResource(R.string.reset_chime_sound_soft_chime)
      ResetChimeSound.WARM_BELL -> stringResource(R.string.reset_chime_sound_warm_bell)
      ResetChimeSound.WOOD_TAP -> stringResource(R.string.reset_chime_sound_wood_tap)
    }
  val clampedVolume = SleepTimerSettings.clampResetChimeVolume(settings.resetChimeVolume)
  return stringResource(
    R.string.smart_sleep_reset_chime_summary,
    styleLabel,
    (clampedVolume * 100f).roundToInt(),
  )
}

@Composable
fun SmartSleepResetChimeBottomSheet(
  settings: SleepTimerSettings,
  onEnabledChange: (Boolean) -> Unit,
  onSoundChange: (ResetChimeSound) -> Unit,
  onVolumeChange: (Float) -> Unit,
  onPreview: (ResetChimeSound?, Float?) -> Unit,
  onStopPreview: () -> Unit,
  onDismissRequest: () -> Unit,
) {
  val safeVolume = SleepTimerSettings.clampResetChimeVolume(settings.resetChimeVolume)
  val initialStep =
    (safeVolume * (100f / RESET_CHIME_STEP_PERCENT))
      .roundToInt()
      .coerceIn(RESET_CHIME_MIN_STEP, RESET_CHIME_MAX_STEP)
  val latestStep by rememberUpdatedState(initialStep)
  val latestOnVolumeChange by rememberUpdatedState(onVolumeChange)
  val latestOnPreview by rememberUpdatedState(onPreview)
  val latestOnStopPreview by rememberUpdatedState(onStopPreview)

  DisposableEffect(Unit) {
    onDispose {
      latestOnStopPreview()
    }
  }

  LissenModalBottomSheet(
    containerColor = colorScheme.background,
    onDismissRequest = onDismissRequest,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(bottom = 24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Text(
        text = stringResource(R.string.smart_sleep_reset_chime_title),
        style = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
      )

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_reset_chime_enabled_title),
        description = stringResource(R.string.smart_sleep_reset_chime_enabled_description),
        initialState = settings.resetChimeEnabled,
        onCheckedChange = onEnabledChange,
      )

      HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))

      SettingsOptionRow(
        title = stringResource(R.string.reset_chime_sound_soft_chime),
        icon = Icons.Outlined.MusicNote,
        selected = settings.resetChimeSound == ResetChimeSound.SOFT_CHIME,
        trailing = Icons.Outlined.Check,
        onClick = {
          onSoundChange(ResetChimeSound.SOFT_CHIME)
          latestOnPreview(ResetChimeSound.SOFT_CHIME, null)
        },
      )

      SettingsOptionRow(
        title = stringResource(R.string.reset_chime_sound_warm_bell),
        icon = Icons.Outlined.NotificationsNone,
        selected = settings.resetChimeSound == ResetChimeSound.WARM_BELL,
        trailing = Icons.Outlined.Check,
        onClick = {
          onSoundChange(ResetChimeSound.WARM_BELL)
          latestOnPreview(ResetChimeSound.WARM_BELL, null)
        },
      )

      SettingsOptionRow(
        title = stringResource(R.string.reset_chime_sound_wood_tap),
        icon = Icons.Outlined.GraphicEq,
        selected = settings.resetChimeSound == ResetChimeSound.WOOD_TAP,
        trailing = Icons.Outlined.Check,
        onClick = {
          onSoundChange(ResetChimeSound.WOOD_TAP)
          latestOnPreview(ResetChimeSound.WOOD_TAP, null)
        },
      )

      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Text(
          text = stringResource(R.string.smart_sleep_reset_chime_volume_title),
          style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(top = 4.dp),
        )

        CommonSlider(
          internalValue = latestStep,
          range = RESET_CHIME_MIN_STEP..RESET_CHIME_MAX_STEP,
          formatHeader = {
            "${it.roundToInt().coerceIn(RESET_CHIME_MIN_STEP, RESET_CHIME_MAX_STEP) * RESET_CHIME_STEP_PERCENT}%"
          },
          formatIndex = { "${it * RESET_CHIME_STEP_PERCENT}%" },
          labeledIndexes = resetChimeLabeledSteps,
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(vertical = 8.dp),
          onUpdate = { value ->
            val nextStep = value.roundToInt().coerceIn(RESET_CHIME_MIN_STEP, RESET_CHIME_MAX_STEP)
            if (nextStep != latestStep) {
              latestOnVolumeChange(nextStep * RESET_CHIME_STEP_PERCENT / 100f)
            }
          },
        )

        Spacer(modifier = Modifier.height(8.dp))

        FilledTonalButton(
          onClick = { latestOnPreview(null, null) },
          modifier = Modifier.fillMaxWidth(),
        ) {
          Icon(
            imageVector = Icons.AutoMirrored.Outlined.VolumeUp,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(text = stringResource(R.string.smart_sleep_reset_chime_preview))
        }
      }
    }
  }
}

@Composable
fun SmartSleepTravelContextBottomSheet(
  settings: SleepTimerSettings,
  learned: SmartSleepLearnedState,
  hasLocationPermission: Boolean,
  hasActivityRecognitionPermission: Boolean,
  onSuppressInAndroidAutoChange: (Boolean) -> Unit,
  onSuppressAboveSpeedChange: (Boolean) -> Unit,
  onStepDetectorChange: (Boolean) -> Unit,
  onLocationPermissionResult: (Boolean) -> Unit,
  onPermissionsUpdated: () -> Unit,
  onUpdateFloat: (SmartSleepThresholdKey, Float?, Boolean?) -> Unit,
  onResetThreshold: (SmartSleepThresholdKey) -> Unit,
  onDismissRequest: () -> Unit,
) {
  val locale = Locale.getDefault()
  val speedUnit = SpeedUnitFormatter.unitForLocale(locale)
  val resolvedSpeedKmh = settings.resolve(learned).speedThresholdKmh
  val speedFormatted = SpeedUnitFormatter.formatThreshold(resolvedSpeedKmh, locale)

  val locationLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
      val granted =
        results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
          results[Manifest.permission.ACCESS_COARSE_LOCATION] == true
      onLocationPermissionResult(granted)
      onPermissionsUpdated()
    }

  val activityLauncher =
    rememberLauncherForActivityResult(
      contract = ActivityResultContracts.RequestPermission(),
    ) {
      onPermissionsUpdated()
    }

  val minDisplaySpeed = SpeedUnitFormatter.kmhToDisplay(SleepTimerSettings.MIN_SPEED_THRESHOLD_KMH, speedUnit).roundToInt()
  val maxDisplaySpeed = SpeedUnitFormatter.kmhToDisplay(SleepTimerSettings.MAX_SPEED_THRESHOLD_KMH, speedUnit).roundToInt()
  val speedRange = minDisplaySpeed..maxDisplaySpeed
  val manualSpeedDisplay =
    SpeedUnitFormatter
      .kmhToDisplay(settings.speedThresholdKmh.manualValue, speedUnit)
      .roundToInt()
      .coerceIn(speedRange)
  val unitLabel =
    when (speedUnit) {
      SpeedUnit.MPH -> "mph"
      SpeedUnit.KMH -> "km/h"
    }

  LissenModalBottomSheet(
    containerColor = colorScheme.background,
    onDismissRequest = onDismissRequest,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(bottom = 24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Text(
        text = stringResource(R.string.smart_sleep_travel_context_title),
        style = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
      )

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_android_auto_title),
        description = stringResource(R.string.smart_sleep_android_auto_description),
        initialState = settings.suppressInAndroidAuto,
        onCheckedChange = onSuppressInAndroidAutoChange,
      )

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_speed_gate_title),
        description = stringResource(R.string.smart_sleep_speed_gate_description, speedFormatted),
        initialState = settings.suppressAboveSpeedEnabled,
        onCheckedChange = { enabled ->
          onSuppressAboveSpeedChange(enabled)
          if (enabled && !hasLocationPermission) {
            locationLauncher.launch(
              arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
              ),
            )
          }
        },
      )

      PermissionStatusRow(
        granted = hasLocationPermission,
        grantedText = stringResource(R.string.smart_sleep_location_permission_granted),
        missingText = stringResource(R.string.smart_sleep_location_permission_missing),
        actionText = stringResource(R.string.smart_sleep_grant_location_permission),
        onRequest = {
          locationLauncher.launch(
            arrayOf(
              Manifest.permission.ACCESS_FINE_LOCATION,
              Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
          )
        },
      )

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_step_detector_title),
        description = stringResource(R.string.smart_sleep_step_detector_description),
        initialState = settings.stepDetectorEnabled,
        onCheckedChange = { enabled ->
          onStepDetectorChange(enabled)
          if (enabled && !hasActivityRecognitionPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activityLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
          }
        },
      )

      PermissionStatusRow(
        granted = hasActivityRecognitionPermission,
        grantedText = stringResource(R.string.smart_sleep_activity_permission_granted),
        missingText = stringResource(R.string.smart_sleep_activity_permission_missing),
        actionText = stringResource(R.string.smart_sleep_grant_activity_permission),
        onRequest = {
          if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            activityLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
          }
        },
      )

      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        LearnableThresholdControlComposable(
          label = stringResource(R.string.smart_sleep_knob_speed_threshold),
          manualStep = manualSpeedDisplay,
          stepRange = speedRange,
          learnEnabled = settings.speedThresholdKmh.learnEnabled,
          manualFormatted = SpeedUnitFormatter.formatThreshold(settings.speedThresholdKmh.manualValue, locale),
          learnedFormatted = learned.speedThresholdKmh?.let { SpeedUnitFormatter.formatThreshold(it, locale) },
          formatStep = { "$it $unitLabel" },
          formatTick = { it },
          onManualStepChange = { displayStep ->
            val kmh = SpeedUnitFormatter.displayToKmh(displayStep.toFloat(), speedUnit)
            onUpdateFloat(SmartSleepThresholdKey.SPEED_THRESHOLD_KMH, kmh, null)
          },
          onLearnEnabledChange = { onUpdateFloat(SmartSleepThresholdKey.SPEED_THRESHOLD_KMH, null, it) },
          onResetLearned = { onResetThreshold(SmartSleepThresholdKey.SPEED_THRESHOLD_KMH) },
        )

        FloatKnobCard(
          label = stringResource(R.string.smart_sleep_knob_cabin_pressure),
          key = SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA,
          param = settings.cabinPressureThresholdHpa,
          learnedValue = learned.cabinPressureThresholdHpa,
          min = SleepTimerSettings.MIN_CABIN_PRESSURE_THRESHOLD_HPA,
          max = SleepTimerSettings.MAX_CABIN_PRESSURE_THRESHOLD_HPA,
          step = 5.0f,
          formatValue = { "${it.roundToInt()} hPa" },
          formatTick = { "${it.roundToInt()}" },
          onUpdateFloat = onUpdateFloat,
          onResetThreshold = onResetThreshold,
        )
      }
    }
  }
}

@Composable
private fun PermissionStatusRow(
  granted: Boolean,
  grantedText: String,
  missingText: String,
  actionText: String,
  onRequest: () -> Unit,
) {
  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .padding(horizontal = 24.dp, vertical = 4.dp),
  ) {
    Text(
      text = if (granted) grantedText else missingText,
      style = typography.bodySmall,
      color = if (granted) colorScheme.primary else colorScheme.onSurfaceVariant,
    )
    if (!granted) {
      Spacer(modifier = Modifier.height(4.dp))
      FilledTonalButton(onClick = onRequest) {
        Text(text = actionText)
      }
    }
  }
}

@Composable
fun SmartSleepTelemetryBottomSheet(
  settings: SleepTimerSettings,
  stats: TelemetryStorageStats,
  isOptimizing: Boolean,
  lastOptimizationStatus: SmartSleepOptimizationStatus,
  onLocalTelemetryEnabledChange: (Boolean) -> Unit,
  onRawImuEnabledChange: (Boolean) -> Unit,
  onAutoOptimizeEnabledChange: (Boolean) -> Unit,
  onMaxStorageMbChange: (Int) -> Unit,
  onOptimizeNow: () -> Unit,
  onExportDataset: (File) -> File?,
  onWipeTelemetry: (File) -> Unit,
  onDismissRequest: () -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var isExporting by remember { mutableStateOf(false) }
  var confirmWipeOpen by remember { mutableStateOf(false) }

  val exportChooserTitle = stringResource(R.string.smart_sleep_export_telemetry_chooser_title)
  val exportFailedMessage = stringResource(R.string.smart_sleep_telemetry_export_failed)
  val appName = stringResource(R.string.app_name)
  val neverOptimizedLabel = stringResource(R.string.smart_sleep_telemetry_last_optimized_never)
  val optimizationMessage =
    when (lastOptimizationStatus) {
      SmartSleepOptimizationStatus.Idle -> {
        null
      }

      SmartSleepOptimizationStatus.InsufficientSessions -> {
        stringResource(R.string.smart_sleep_telemetry_opt_insufficient_sessions)
      }

      is SmartSleepOptimizationStatus.Success -> {
        stringResource(
          R.string.smart_sleep_telemetry_opt_success,
          lastOptimizationStatus.sessions,
          lastOptimizationStatus.knobs,
        )
      }

      is SmartSleepOptimizationStatus.Failed -> {
        stringResource(
          R.string.smart_sleep_telemetry_opt_failed,
          lastOptimizationStatus.detail?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.smart_sleep_telemetry_opt_unknown_error),
        )
      }
    }

  val usedMbText = formatMegabytes(stats.usedBytes)
  val budgetMb = (stats.budgetBytes / BYTES_PER_MB).toInt().coerceAtLeast(SleepTimerSettings.MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB)
  val lastOptimizedText = formatOptimizedTimestamp(stats.lastOptimizedAtEpochMs, neverOptimizedLabel)
  val rawHoursText = String.format(Locale.getDefault(), "%.1f", stats.rawWaveformHours)

  val currentStorageStep = storageMbToStep(settings.localTelemetryMaxStorageMb)
  val latestStorageStep by rememberUpdatedState(currentStorageStep)
  val latestOnMaxStorageMbChange by rememberUpdatedState(onMaxStorageMbChange)

  LissenModalBottomSheet(
    containerColor = colorScheme.background,
    onDismissRequest = onDismissRequest,
  ) {
    Column(
      modifier =
        Modifier
          .fillMaxWidth()
          .padding(bottom = 24.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(
          text = stringResource(R.string.smart_sleep_telemetry_title),
          style = typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
          modifier = Modifier.padding(bottom = 8.dp),
        )

        Surface(
          shape = RoundedCornerShape(12.dp),
          color = colorScheme.surfaceContainerLow,
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(vertical = 4.dp),
        ) {
          Column(modifier = Modifier.padding(12.dp)) {
            Text(
              text =
                stringResource(
                  R.string.smart_sleep_telemetry_stats_line,
                  stats.sessionCount,
                  usedMbText,
                  budgetMb,
                  lastOptimizedText,
                ),
              style = typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
              color = colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
              text =
                stringResource(
                  R.string.smart_sleep_telemetry_stats_subline,
                  stats.labeledSessionCount,
                  rawHoursText,
                ),
              style = typography.bodySmall,
              color = colorScheme.onSurfaceVariant,
            )
            if (optimizationMessage != null) {
              Spacer(modifier = Modifier.height(4.dp))
              Text(
                text = optimizationMessage,
                style = typography.bodySmall,
                color = colorScheme.primary,
              )
            }
          }
        }
      }

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_telemetry_local_title),
        description = stringResource(R.string.smart_sleep_telemetry_local_description),
        initialState = settings.localTelemetryEnabled,
        onCheckedChange = onLocalTelemetryEnabledChange,
      )

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_telemetry_raw_imu_title),
        description = stringResource(R.string.smart_sleep_telemetry_raw_imu_description),
        initialState = settings.rawWaveformFlightRecorderEnabled,
        enabled = settings.localTelemetryEnabled,
        onCheckedChange = onRawImuEnabledChange,
      )

      SettingsToggleItem(
        title = stringResource(R.string.smart_sleep_telemetry_auto_optimize_title),
        description = stringResource(R.string.smart_sleep_telemetry_auto_optimize_description),
        initialState = settings.autoReplayOptimizationEnabled,
        enabled = settings.localTelemetryEnabled,
        onCheckedChange = onAutoOptimizeEnabledChange,
      )

      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

        Text(
          text = stringResource(R.string.smart_sleep_telemetry_storage_cap_title),
          style = typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(top = 4.dp),
        )

        CommonSlider(
          internalValue = currentStorageStep,
          range = STORAGE_MIN_STEP..STORAGE_MAX_STEP,
          formatHeader = { "${stepToStorageMb(it.roundToInt())} MB" },
          formatIndex = { stepToStorageMb(it) },
          labeledIndexes = storageLabeledSteps,
          modifier =
            Modifier
              .fillMaxWidth()
              .padding(vertical = 8.dp),
          onUpdate = { sliderValue ->
            val nextStep = sliderValue.roundToInt().coerceIn(STORAGE_MIN_STEP, STORAGE_MAX_STEP)
            if (nextStep != latestStorageStep) {
              latestOnMaxStorageMbChange(stepToStorageMb(nextStep))
            }
          },
        )

        Spacer(modifier = Modifier.height(8.dp))

        Button(
          onClick = onOptimizeNow,
          enabled = !isOptimizing,
          modifier = Modifier.fillMaxWidth(),
        ) {
          if (isOptimizing) {
            CircularProgressIndicator(
              modifier = Modifier.size(16.dp),
              strokeWidth = 2.dp,
              color = colorScheme.onPrimary,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = stringResource(R.string.smart_sleep_telemetry_optimizing))
          } else {
            Text(text = stringResource(R.string.smart_sleep_telemetry_optimize_now))
          }
        }

        Spacer(modifier = Modifier.height(8.dp))

        FilledTonalButton(
          onClick = {
            if (isExporting) return@FilledTonalButton
            isExporting = true
            scope.launch {
              try {
                val exported = withContext(Dispatchers.IO) { onExportDataset(context.cacheDir) }
                if (exported != null) {
                  context.shareFile(
                    file = exported,
                    mimeType = "application/zip",
                    chooserTitle = exportChooserTitle,
                    subjectLabel = "$appName smart sleep dataset",
                  )
                } else {
                  Toast.makeText(context, exportFailedMessage, Toast.LENGTH_SHORT).show()
                }
              } finally {
                isExporting = false
              }
            }
          },
          enabled = !isExporting,
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(text = stringResource(R.string.smart_sleep_telemetry_export_zip))
        }

        Spacer(modifier = Modifier.height(8.dp))

        OutlinedButton(
          onClick = { confirmWipeOpen = true },
          colors = ButtonDefaults.outlinedButtonColors(contentColor = colorScheme.error),
          modifier = Modifier.fillMaxWidth(),
        ) {
          Text(text = stringResource(R.string.smart_sleep_telemetry_wipe))
        }
      }
    }
  }

  if (confirmWipeOpen) {
    AlertDialog(
      onDismissRequest = { confirmWipeOpen = false },
      title = { Text(text = stringResource(R.string.smart_sleep_telemetry_wipe_confirm_title)) },
      text = { Text(text = stringResource(R.string.smart_sleep_telemetry_wipe_confirm_message)) },
      confirmButton = {
        TextButton(
          onClick = {
            confirmWipeOpen = false
            onWipeTelemetry(context.cacheDir)
          },
        ) {
          Text(
            text = stringResource(R.string.smart_sleep_telemetry_wipe_confirm_button),
            color = colorScheme.error,
          )
        }
      },
      dismissButton = {
        TextButton(onClick = { confirmWipeOpen = false }) {
          Text(text = stringResource(R.string.smart_sleep_telemetry_cancel_button))
        }
      },
    )
  }
}

@Composable
private fun IntKnobCard(
  label: String,
  key: SmartSleepThresholdKey,
  param: LearnableInt,
  learnedValue: Int?,
  range: IntRange,
  unitSuffix: String,
  onUpdateInt: (SmartSleepThresholdKey, Int?, Boolean?) -> Unit,
  onResetThreshold: (SmartSleepThresholdKey) -> Unit,
) {
  LearnableThresholdControlComposable(
    label = label,
    manualStep = param.manualValue.coerceIn(range),
    stepRange = range,
    learnEnabled = param.learnEnabled,
    manualFormatted = "${param.manualValue} $unitSuffix",
    learnedFormatted = learnedValue?.let { "$it $unitSuffix" },
    formatStep = { "$it $unitSuffix" },
    formatTick = { it },
    onManualStepChange = { onUpdateInt(key, it, null) },
    onLearnEnabledChange = { onUpdateInt(key, null, it) },
    onResetLearned = { onResetThreshold(key) },
  )
}

@Composable
private fun SteppedIntKnobCard(
  label: String,
  key: SmartSleepThresholdKey,
  param: LearnableInt,
  learnedValue: Int?,
  min: Int,
  max: Int,
  stepSize: Int,
  unitSuffix: String,
  onUpdateInt: (SmartSleepThresholdKey, Int?, Boolean?) -> Unit,
  onResetThreshold: (SmartSleepThresholdKey) -> Unit,
) {
  val minStep = (min.toFloat() / stepSize).roundToInt()
  val maxStep = (max.toFloat() / stepSize).roundToInt()
  val stepRange = minStep..maxStep
  val currentStep = (param.manualValue.toFloat() / stepSize).roundToInt().coerceIn(stepRange)

  LearnableThresholdControlComposable(
    label = label,
    manualStep = currentStep,
    stepRange = stepRange,
    learnEnabled = param.learnEnabled,
    manualFormatted = "${param.manualValue} $unitSuffix",
    learnedFormatted = learnedValue?.let { "$it $unitSuffix" },
    formatStep = { "${(it * stepSize).coerceIn(min, max)} $unitSuffix" },
    formatTick = { (it * stepSize).coerceIn(min, max) },
    onManualStepChange = { onUpdateInt(key, (it * stepSize).coerceIn(min, max), null) },
    onLearnEnabledChange = { onUpdateInt(key, null, it) },
    onResetLearned = { onResetThreshold(key) },
  )
}

@Composable
private fun FloatKnobCard(
  label: String,
  key: SmartSleepThresholdKey,
  param: LearnableFloat,
  learnedValue: Float?,
  min: Float,
  max: Float,
  step: Float,
  formatValue: (Float) -> String,
  formatTick: (Float) -> String,
  onUpdateFloat: (SmartSleepThresholdKey, Float?, Boolean?) -> Unit,
  onResetThreshold: (SmartSleepThresholdKey) -> Unit,
  signalEnabled: Boolean? = null,
  onSignalEnabledChange: ((Boolean) -> Unit)? = null,
  liveReading: LiveSignalReading? = null,
) {
  val minStep = (min / step).roundToInt()
  val maxStep = (max / step).roundToInt()
  val stepRange = minStep..maxStep
  val currentStep = (param.manualValue / step).roundToInt().coerceIn(stepRange)

  LearnableThresholdControlComposable(
    label = label,
    manualStep = currentStep,
    stepRange = stepRange,
    learnEnabled = param.learnEnabled,
    manualFormatted = formatValue(param.manualValue),
    learnedFormatted = learnedValue?.let(formatValue),
    signalEnabled = signalEnabled,
    onSignalEnabledChange = onSignalEnabledChange,
    liveReading = liveReading,
    formatStep = { formatValue((it * step).coerceIn(min, max)) },
    formatTick = { formatTick((it * step).coerceIn(min, max)) },
    onManualStepChange = { onUpdateFloat(key, (it * step).coerceIn(min, max), null) },
    onLearnEnabledChange = { onUpdateFloat(key, null, it) },
    onResetLearned = { onResetThreshold(key) },
  )
}

@Composable
private fun MultiplierCard(
  descriptor: MultiplierDescriptor,
  settings: SleepTimerSettings,
  learned: SmartSleepLearnedState,
  liveReading: LiveSignalReading?,
  onUpdateFloat: (SmartSleepThresholdKey, Float?, Boolean?) -> Unit,
  onSetThresholdEnabled: (SmartSleepThresholdKey, Boolean) -> Unit,
  onResetThreshold: (SmartSleepThresholdKey) -> Unit,
) {
  FloatKnobCard(
    label = stringResource(descriptor.labelRes),
    key = descriptor.key,
    param = descriptor.param(settings),
    learnedValue = descriptor.learned(learned),
    min = if (descriptor.isBoost) SmartSleepLearnedState.MIN_BOOST_MULTIPLIER else SmartSleepLearnedState.MIN_SLOWDOWN_MULTIPLIER,
    max = if (descriptor.isBoost) SmartSleepLearnedState.MAX_BOOST_MULTIPLIER else SmartSleepLearnedState.MAX_SLOWDOWN_MULTIPLIER,
    step = MULTIPLIER_STEP,
    formatValue = { String.format(Locale.US, "%.2fx", it) },
    formatTick = { String.format(Locale.US, "%.2f", it) },
    onUpdateFloat = onUpdateFloat,
    onResetThreshold = onResetThreshold,
    signalEnabled = descriptor.param(settings).enabled,
    onSignalEnabledChange = { onSetThresholdEnabled(descriptor.key, it) },
    liveReading = liveReading,
  )
}

private val TUNING_THRESHOLD_KEYS: Set<SmartSleepThresholdKey> =
  setOf(
    SmartSleepThresholdKey.SCHEDULE_START_MINUTES,
    SmartSleepThresholdKey.SCHEDULE_END_MINUTES,
    SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES,
    SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES,
    SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2,
    SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2,
    SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S,
    SmartSleepThresholdKey.DARK_LUX_THRESHOLD,
    SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD,
    SmartSleepThresholdKey.CANARY_FADE_SECONDS,
    SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2,
    SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES,
    SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD,
    SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD,
    SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS,
    SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES,
  )

internal fun formatMinuteOfDay(
  minuteOfDay: Int,
  is24Hour: Boolean = true,
): String {
  val clean = minuteOfDay.coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY)
  val hour = clean / 60
  val minute = clean % 60
  if (is24Hour) {
    return String.format(Locale.getDefault(), "%02d:%02d", hour, minute)
  }
  val amPm = if (hour < 12) "AM" else "PM"
  val hour12 =
    when (val h = hour % 12) {
      0 -> 12
      else -> h
    }
  return String.format(Locale.getDefault(), "%d:%02d %s", hour12, minute, amPm)
}

internal fun formatMegabytes(bytes: Long): String {
  val mb = bytes.coerceAtLeast(0L) / BYTES_PER_MB.toDouble()
  return String.format(Locale.getDefault(), "%.1f", mb)
}

private fun formatOptimizedTimestamp(
  epochMs: Long?,
  neverLabel: String,
): String {
  if (epochMs == null) return neverLabel
  return runCatching {
    Instant
      .ofEpochMilli(epochMs)
      .atZone(ZoneId.systemDefault())
      .format(DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.getDefault()))
  }.getOrDefault(neverLabel)
}

private fun storageMbToStep(mb: Int): Int {
  val clamped =
    mb.coerceIn(
      SleepTimerSettings.MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB,
      SleepTimerSettings.MAX_LOCAL_TELEMETRY_MAX_STORAGE_MB,
    )
  return if (clamped >= SleepTimerSettings.MAX_LOCAL_TELEMETRY_MAX_STORAGE_MB) {
    STORAGE_MAX_STEP
  } else {
    (clamped.toFloat() / STORAGE_STEP_MB).roundToInt().coerceIn(STORAGE_MIN_STEP, STORAGE_MAX_STEP)
  }
}

private fun stepToStorageMb(step: Int): Int {
  val clamped = step.coerceIn(STORAGE_MIN_STEP, STORAGE_MAX_STEP)
  return if (clamped >= STORAGE_MAX_STEP) {
    SleepTimerSettings.MAX_LOCAL_TELEMETRY_MAX_STORAGE_MB
  } else {
    (clamped * STORAGE_STEP_MB).coerceIn(
      SleepTimerSettings.MIN_LOCAL_TELEMETRY_MAX_STORAGE_MB,
      SleepTimerSettings.MAX_LOCAL_TELEMETRY_MAX_STORAGE_MB,
    )
  }
}

private const val MULTIPLIER_STEP = 0.05f
private const val BYTES_PER_MB = 1024L * 1024L
private const val STORAGE_STEP_MB = 25
private const val STORAGE_MIN_STEP = 1
private const val STORAGE_MAX_STEP = 41
private val storageLabeledSteps = listOf(1, 4, 10, 20, 30, 41)
private const val RESET_CHIME_MIN_STEP = 1
private const val RESET_CHIME_MAX_STEP = 20
private const val RESET_CHIME_STEP_PERCENT = 5
private val resetChimeLabeledSteps = listOf(1, 5, 10, 15, 20)
