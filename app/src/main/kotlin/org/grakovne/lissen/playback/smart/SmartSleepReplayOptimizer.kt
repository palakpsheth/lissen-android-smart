package org.grakovne.lissen.playback.smart

import org.grakovne.lissen.domain.AudioOutputRoute
import org.grakovne.lissen.domain.ImuBurstWindow
import org.grakovne.lissen.domain.NetworkTransport
import org.grakovne.lissen.domain.ReplayableSessionRecord
import org.grakovne.lissen.domain.ResolvedSmartSleepThresholds
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepEventType
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepOutcomeType
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.TelemetryFrame1Hz
import org.grakovne.lissen.domain.TimerActivationSource
import org.grakovne.lissen.domain.TravelContextRules
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class ReplayOptimizationResult(
  val updatedState: SmartSleepLearnedState,
  val initialLoss: Float,
  val finalLoss: Float,
  val sessionsEvaluated: Int,
  val optimizedKnobsCount: Int,
)

@Singleton
class SmartSleepReplayOptimizer
  @Inject
  constructor() {
    fun optimize(
      settings: SleepTimerSettings,
      currentLearned: SmartSleepLearnedState,
      sessions: List<ReplayableSessionRecord>,
      nowEpochMs: Long,
    ): ReplayOptimizationResult {
      val cleanSettings = settings.clamped()
      val cleanLearned = currentLearned.clamped()
      val localGroundPressureHpa = calibrateLocalGroundPressure(cleanLearned.localGroundPressureHpa, sessions)
      var bestState = cleanLearned.copy(localGroundPressureHpa = localGroundPressureHpa)
      val initialResolved = cleanSettings.resolve(bestState)

      val labeledSessions =
        sessions.filter { record ->
          val label = record.manifest.outcomeLabel
          label != null && label.outcomeType != SmartSleepOutcomeType.UNLABELED
        }

      val prepared =
        labeledSessions.mapNotNull { record ->
          if (record.frames1Hz.isEmpty()) {
            return@mapNotNull null
          }
          prepareSession(record, nowEpochMs, initialResolved)
        }

      val sessionsCount = prepared.size

      if (sessionsCount == 0 && labeledSessions.size < MIN_SESSIONS_FOR_THRESHOLDS && sessions.all { it.bursts20Hz.isEmpty() }) {
        val stateWithGround =
          if (localGroundPressureHpa != cleanLearned.localGroundPressureHpa) {
            enforceImmutableDisabledKnobs(
              settings = cleanSettings,
              original = cleanLearned,
              updated = cleanLearned.copy(localGroundPressureHpa = localGroundPressureHpa).clamped(),
            )
          } else {
            cleanLearned
          }
        return ReplayOptimizationResult(
          updatedState = stateWithGround,
          initialLoss = 0f,
          finalLoss = 0f,
          sessionsEvaluated = 0,
          optimizedKnobsCount = 0,
        )
      }

      val engine = SmartSleepScoreEngine(initialResolved, TimerActivationSource.MANUAL, localGroundPressureHpa)
      val totalWeight = prepared.sumOf { it.recencyWeight }.coerceAtLeast(1e-9)
      val sessionLosses = DoubleArray(sessionsCount)

      val initialLoss =
        if (sessionsCount > 0) {
          evaluateAllSessions(
            engine = engine,
            prepared = prepared,
            resolved = initialResolved,
            localGroundPressureHpa = localGroundPressureHpa,
            sessionLossesOut = sessionLosses,
            totalWeight = totalWeight,
            settings = cleanSettings,
            candidateState = bestState,
          )
        } else {
          0.0
        }
      var bestLoss = initialLoss

      // Cold-start burn-in guard: N >= 3 for replay thresholds, N >= 5 for multipliers
      if (sessionsCount >= MIN_SESSIONS_FOR_THRESHOLDS) {
        val trustScale = trustRegionScale(sessionsCount)
        val candidateKnobs =
          buildList {
            add(SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES)
            add(SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES)
            add(SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2)
            add(SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2)
            add(SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S)
            add(SmartSleepThresholdKey.DARK_LUX_THRESHOLD)
            add(SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD)
            add(SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD)
            add(SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD)
            add(SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS)
            add(SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES)
            add(SmartSleepThresholdKey.SPEED_THRESHOLD_KMH)
            add(SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA)
            if (sessionsCount >= MIN_SESSIONS_FOR_MULTIPLIERS) {
              add(SmartSleepThresholdKey.DARK_LUX_BOOST)
              add(SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN)
              add(SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST)
              add(SmartSleepThresholdKey.DAYTIME_SLOWDOWN)
              add(SmartSleepThresholdKey.CHARGING_BOOST)
              add(SmartSleepThresholdKey.DND_BOOST)
              add(SmartSleepThresholdKey.NEXT_ALARM_BOOST)
              add(SmartSleepThresholdKey.FACE_DOWN_BOOST)
              add(SmartSleepThresholdKey.QUIET_DIM_BOOST)
              add(SmartSleepThresholdKey.LOCK_DURATION_BOOST)
              add(SmartSleepThresholdKey.WIFI_FLIGHT_BOOST)
              add(SmartSleepThresholdKey.CELLULAR_SLOWDOWN)
              add(SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST)
              add(SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN)
            }
          }

        val activeKnobs =
          candidateKnobs.filter { key ->
            isLearnEnabled(cleanSettings, key) && prepared.any { it.isAffectedBy(key) }
          }

        val trialLosses = DoubleArray(sessionsCount)
        val passStepFactors = floatArrayOf(1.0f, 0.35f, 0.12f)

        for (stepFactor in passStepFactors) {
          var improvedInPass = false
          for (key in activeKnobs) {
            val spec = knobSpec(cleanSettings, cleanLearned, key, trustScale) ?: continue
            val currentVal = getKnobValue(cleanSettings, bestState, key)
            val step = spec.baseStep * stepFactor
            if (step < spec.minStep * 0.5f) continue

            val effectiveStep = maxOf(step, spec.minStep)
            var bestForKnob = currentVal
            var improvedKnob = false

            for (dir in intArrayOf(1, -1)) {
              var probes = 0
              var candidateVal = snapValue(bestForKnob + dir * effectiveStep, spec)
              while (probes < MAX_PROBES_PER_DIR && abs(candidateVal - bestForKnob) >= spec.minStep * 0.5f) {
                probes++
                val candidateState =
                  enforceImmutableDisabledKnobs(
                    settings = cleanSettings,
                    original = cleanLearned,
                    updated = capCoupledDarkLux(cleanSettings, setKnobValue(bestState, key, candidateVal).clamped()),
                  )
                val candidateResolved = cleanSettings.resolve(candidateState)
                val loss =
                  evaluateAffectedSessions(
                    engine = engine,
                    prepared = prepared,
                    key = key,
                    resolved = candidateResolved,
                    localGroundPressureHpa = localGroundPressureHpa,
                    baselineLosses = sessionLosses,
                    trialLossesOut = trialLosses,
                    totalWeight = totalWeight,
                    settings = cleanSettings,
                    candidateState = candidateState,
                  )
                if (loss + IMPROVEMENT_EPSILON < bestLoss) {
                  bestLoss = loss
                  bestState = candidateState
                  bestForKnob = candidateVal
                  trialLosses.copyInto(sessionLosses)
                  improvedKnob = true
                  improvedInPass = true
                  candidateVal = snapValue(bestForKnob + dir * effectiveStep, spec)
                } else {
                  break
                }
              }
              if (improvedKnob) break
            }
          }
          if (!improvedInPass && stepFactor < 0.2f) break
        }
      }

      // 20 Hz IMU burst DSP evaluation (shakeThresholdMs2, canaryFadeSeconds, mattress/handheld/gyro refinement)
      val preBurstState = bestState
      val burstProposedState =
        enforceImmutableDisabledKnobs(
          settings = cleanSettings,
          original = cleanLearned,
          updated =
            applyBurstDspUpdates(
              settings = cleanSettings,
              currentState = preBurstState,
              sessions = sessions,
              allowMotionThresholds = sessionsCount >= MIN_SESSIONS_FOR_THRESHOLDS,
            ),
        )

      // Shake & canary fade burst updates do not participate in 1 Hz replay; keep unconditionally.
      var acceptedBurstState =
        preBurstState.copy(
          shakeThresholdMs2 = burstProposedState.shakeThresholdMs2,
          canaryFadeSeconds = burstProposedState.canaryFadeSeconds,
        )

      // Validate each changed 1 Hz replay-relevant motion burst knob using the exact same
      // evaluateAllSessions objective (motion burst thresholds are excluded from L2 prior).
      if (sessionsCount >= MIN_SESSIONS_FOR_THRESHOLDS) {
        val trialLosses = DoubleArray(sessionsCount)
        val motionBurstTrials =
          listOf(
            (burstProposedState.mattressTossThresholdMs2 != acceptedBurstState.mattressTossThresholdMs2) to
              { s: SmartSleepLearnedState -> s.copy(mattressTossThresholdMs2 = burstProposedState.mattressTossThresholdMs2) },
            (burstProposedState.handheldTremorRmsMs2 != acceptedBurstState.handheldTremorRmsMs2) to
              { s: SmartSleepLearnedState -> s.copy(handheldTremorRmsMs2 = burstProposedState.handheldTremorRmsMs2) },
            (burstProposedState.gyroHandheldThresholdRadS != acceptedBurstState.gyroHandheldThresholdRadS) to
              { s: SmartSleepLearnedState -> s.copy(gyroHandheldThresholdRadS = burstProposedState.gyroHandheldThresholdRadS) },
          )
        for ((changed, applyTrial) in motionBurstTrials) {
          if (!changed) continue
          val trialState = applyTrial(acceptedBurstState)
          val trialLoss =
            evaluateAllSessions(
              engine = engine,
              prepared = prepared,
              resolved = cleanSettings.resolve(trialState),
              localGroundPressureHpa = localGroundPressureHpa,
              sessionLossesOut = trialLosses,
              totalWeight = totalWeight,
              settings = cleanSettings,
              candidateState = trialState,
            )
          if (trialLoss.isFinite() && trialLoss <= bestLoss + LOSS_TIE_EPSILON) {
            acceptedBurstState = trialState
            if (trialLoss < bestLoss) {
              bestLoss = trialLoss
            }
          }
        }
      }
      bestState = acceptedBurstState

      // Post-replay scheduleEndMinutes & extraPreFadeRewindMinutes learning
      // (completes 31/32 replay-optimized knobs + localGroundPressureHpa; scheduleStartMinutes is learned online)
      bestState =
        enforceImmutableDisabledKnobs(
          settings = cleanSettings,
          original = cleanLearned,
          updated =
            applyScheduleAndRewindUpdates(
              settings = cleanSettings,
              currentState = bestState,
              labeledSessions = labeledSessions,
            ),
        )

      val finalLossFloat = bestLoss.toFloat().takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f
      val initialLossFloat = initialLoss.toFloat().takeIf { it.isFinite() }?.coerceAtLeast(0f) ?: 0f

      val finalizedState =
        enforceImmutableDisabledKnobs(
          settings = cleanSettings,
          original = cleanLearned,
          updated =
            capCoupledDarkLux(
              settings = cleanSettings,
              state =
                bestState
                  .copy(
                    localGroundPressureHpa = localGroundPressureHpa,
                    trainedSessionsCount = maxOf(cleanLearned.trainedSessionsCount, maxOf(sessionsCount, labeledSessions.size)),
                    lastOptimizedAtEpochMs = nowEpochMs,
                    lastReplayLoss = finalLossFloat,
                  ).clamped(),
            ),
        )
      val optimizedCount = countChangedKnobs(cleanSettings, cleanLearned, finalizedState)

      return ReplayOptimizationResult(
        updatedState = finalizedState,
        initialLoss = initialLossFloat,
        finalLoss = finalLossFloat,
        sessionsEvaluated = sessionsCount,
        optimizedKnobsCount = optimizedCount,
      )
    }

    private fun applyScheduleAndRewindUpdates(
      settings: SleepTimerSettings,
      currentState: SmartSleepLearnedState,
      labeledSessions: List<ReplayableSessionRecord>,
    ): SmartSleepLearnedState {
      var updated = currentState
      updated = learnScheduleEndMinutes(settings, updated, labeledSessions)
      updated = learnExtraPreFadeRewindMinutes(settings, updated, labeledSessions)
      return updated.clamped()
    }

    private fun learnScheduleEndMinutes(
      settings: SleepTimerSettings,
      currentState: SmartSleepLearnedState,
      labeledSessions: List<ReplayableSessionRecord>,
    ): SmartSleepLearnedState {
      if (!settings.scheduleEndMinutes.learnEnabled || labeledSessions.size < MIN_SESSIONS_FOR_THRESHOLDS) {
        return currentState
      }
      val wakeMinutes = labeledSessions.mapNotNull(::extractWakeLocalMinuteOfDay)
      val targetMinute = circularMeanMinuteOfDay(wakeMinutes) ?: return currentState
      val currentEffective =
        (currentState.scheduleEndMinutes ?: settings.scheduleEndMinutes.manualValue)
          .coerceIn(0, SleepTimerSettings.MAX_MINUTE_OF_DAY)
      return if (targetMinute != currentEffective) {
        currentState.copy(scheduleEndMinutes = targetMinute)
      } else {
        currentState
      }
    }

    private fun extractWakeLocalMinuteOfDay(record: ReplayableSessionRecord): Int? {
      val label = record.manifest.outcomeLabel ?: return null
      if (label.outcomeType == SmartSleepOutcomeType.DAYTIME_AWAKE_CALIBRATION) return null
      val isSleepOutcome = isLabeledSleepOutcome(label.outcomeType)
      val unlockEpochMs = label.morningUnlockEpochMs
      val closedEpochMs = label.closedAtEpochMs.takeIf { it > 0L } ?: record.manifest.endedAtEpochMs

      if (!isSleepOutcome && unlockEpochMs == null) return null

      val utcOffsetMinutes = record.frames1Hz.lastOrNull()?.utcOffsetMinutes ?: 0
      if (unlockEpochMs != null) {
        val minute = epochMsToLocalMinuteOfDay(unlockEpochMs, utcOffsetMinutes)
        val postExpiryDelayMs = closedEpochMs?.let { unlockEpochMs - it }
        val isPlausiblePostExpiryWake =
          postExpiryDelayMs != null &&
            postExpiryDelayMs in MIN_POST_EXPIRY_WAKE_DELAY_MS..MAX_POST_EXPIRY_WAKE_DELAY_MS
        return minute.takeIf { it in WAKE_WINDOW_START_MINUTE..WAKE_WINDOW_END_MINUTE || isPlausiblePostExpiryWake }
      }

      val fallbackEpochMs = closedEpochMs ?: return null
      val minute = epochMsToLocalMinuteOfDay(fallbackEpochMs, utcOffsetMinutes)
      return minute.takeIf { it in WAKE_WINDOW_START_MINUTE..WAKE_WINDOW_END_MINUTE }
    }

    private fun learnExtraPreFadeRewindMinutes(
      settings: SleepTimerSettings,
      currentState: SmartSleepLearnedState,
      labeledSessions: List<ReplayableSessionRecord>,
    ): SmartSleepLearnedState {
      if (!settings.extraPreFadeRewindMinutes.learnEnabled || labeledSessions.size < MIN_SESSIONS_FOR_THRESHOLDS) {
        return currentState
      }
      val idealTargets =
        labeledSessions.mapNotNull { record ->
          val label = record.manifest.outcomeLabel ?: return@mapNotNull null
          if (!isLabeledSleepOutcome(label.outcomeType)) return@mapNotNull null
          val netSeekSec = label.netMorningSeekSeconds?.takeIf { it.isFinite() } ?: return@mapNotNull null
          val trailingSpeed =
            record.frames1Hz
              .lastOrNull()
              ?.playbackSpeed
              ?.takeIf { it.isFinite() && it >= MIN_VALID_PLAYBACK_SPEED }
              ?.toDouble()
              ?: 1.0
          val wallClockSeekSeconds = netSeekSec / trailingSpeed
          val appliedMinutes =
            record.manifest.appliedExtraRewindMinutes.coerceIn(
              SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
              SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
            )
          (appliedMinutes.toDouble() - (wallClockSeekSeconds / 60.0))
            .roundToInt()
            .coerceIn(
              SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
              SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
            )
        }
      if (idealTargets.isEmpty()) return currentState

      val currentMinutes =
        (currentState.extraPreFadeRewindMinutes ?: settings.extraPreFadeRewindMinutes.manualValue)
          .coerceIn(
            SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES,
            SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES,
          )
      val currentError = idealTargets.sumOf { abs(currentMinutes - it) }
      var bestCandidate = currentMinutes
      var bestError = currentError

      for (candidate in SleepTimerSettings.MIN_EXTRA_PRE_FADE_REWIND_MINUTES..SleepTimerSettings.MAX_EXTRA_PRE_FADE_REWIND_MINUTES) {
        val candidateError = idealTargets.sumOf { abs(candidate - it) }
        if (
          candidateError < bestError ||
          (candidateError == bestError && abs(candidate - currentMinutes) < abs(bestCandidate - currentMinutes))
        ) {
          bestError = candidateError
          bestCandidate = candidate
        }
      }

      return if (bestError < currentError && bestCandidate != currentMinutes) {
        currentState.copy(extraPreFadeRewindMinutes = bestCandidate)
      } else {
        currentState
      }
    }

    private fun isLabeledSleepOutcome(outcomeType: SmartSleepOutcomeType): Boolean =
      outcomeType == SmartSleepOutcomeType.EXACT_HIT ||
        outcomeType == SmartSleepOutcomeType.OVERRUN_MORNING_REWIND ||
        outcomeType == SmartSleepOutcomeType.OVER_REWIND_MORNING_SKIP

    private fun epochMsToLocalMinuteOfDay(
      epochMs: Long,
      utcOffsetMinutes: Int,
    ): Int {
      val localEpochMs = epochMs + utcOffsetMinutes.toLong() * 60_000L
      val totalMinutes = Math.floorDiv(localEpochMs, 60_000L)
      return Math.floorMod(totalMinutes, SleepTimerSettings.MINUTES_PER_DAY.toLong()).toInt()
    }

    private fun circularMeanMinuteOfDay(minutes: List<Int>): Int? {
      if (minutes.isEmpty()) return null
      val twoPi = 2.0 * PI
      var sumCos = 0.0
      var sumSin = 0.0
      for (m in minutes) {
        val norm = Math.floorMod(m, SleepTimerSettings.MINUTES_PER_DAY)
        val theta = twoPi * (norm.toDouble() / SleepTimerSettings.MINUTES_PER_DAY.toDouble())
        sumCos += cos(theta)
        sumSin += sin(theta)
      }
      if (hypot(sumCos, sumSin) < CIRCULAR_MEAN_EPSILON) return null
      val angle = atan2(sumSin, sumCos)
      val positiveAngle = if (angle < 0.0) angle + twoPi else angle
      val minute = (positiveAngle / twoPi * SleepTimerSettings.MINUTES_PER_DAY).roundToInt()
      return Math.floorMod(minute, SleepTimerSettings.MINUTES_PER_DAY)
    }

    private fun applyBurstDspUpdates(
      settings: SleepTimerSettings,
      currentState: SmartSleepLearnedState,
      sessions: List<ReplayableSessionRecord>,
      allowMotionThresholds: Boolean,
    ): SmartSleepLearnedState {
      var updated = currentState
      val allBursts = sessions.flatMap { it.bursts20Hz }

      // 1. Shake rescue bursts (N_min = 2 bursts; anchored to manual value for strict idempotency)
      val shakeBursts = allBursts.filter { it.triggerEvent == SmartSleepEventType.SHAKE_RESCUE && it.samples.isNotEmpty() }
      if (settings.shakeThresholdMs2.learnEnabled && shakeBursts.size >= MIN_BURSTS_FOR_SHAKE_FADE) {
        val secondPeaks = shakeBursts.mapNotNull(::extractSecondHighestPeakIn600ms)
        if (secondPeaks.size >= MIN_BURSTS_FOR_SHAKE_FADE) {
          val medianPeak = median(secondPeaks)
          val target =
            (medianPeak * SHAKE_BURST_MARGIN).coerceIn(
              SleepTimerSettings.MIN_SHAKE_THRESHOLD_MS2,
              SleepTimerSettings.MAX_SHAKE_THRESHOLD_MS2,
            )
          val anchor = settings.shakeThresholdMs2.manualValue
          val current = currentState.shakeThresholdMs2 ?: anchor
          val bounded =
            target.coerceIn(
              anchor - SHAKE_TRUST_RADIUS_MS2,
              anchor + SHAKE_TRUST_RADIUS_MS2,
            )
          if (abs(bounded - current) >= 0.05f) {
            updated = updated.copy(shakeThresholdMs2 = bounded)
          }
        }
      }

      // 2. Canary fade reaction latency across >= 2 rescued fade events
      if (settings.canaryFadeSeconds.learnEnabled) {
        val rescueLatenciesSec = extractFadeRescueLatenciesSeconds(sessions)
        if (rescueLatenciesSec.size >= MIN_BURSTS_FOR_SHAKE_FADE) {
          val sorted = rescueLatenciesSec.sorted()
          val p90 = sorted[((sorted.size - 1) * 0.9f).roundToInt()]
          val targetSec =
            (p90 + CANARY_FADE_HEADROOM_SECONDS)
              .roundToInt()
              .coerceIn(SleepTimerSettings.MIN_CANARY_FADE_SECONDS, SleepTimerSettings.MAX_CANARY_FADE_SECONDS)
          val anchor = settings.canaryFadeSeconds.manualValue
          val current = currentState.canaryFadeSeconds ?: anchor
          val bounded = targetSec.coerceIn(anchor - CANARY_FADE_TRUST_RADIUS_SEC, anchor + CANARY_FADE_TRUST_RADIUS_SEC)
          if (bounded != current) {
            updated = updated.copy(canaryFadeSeconds = bounded)
          }
        }
      }

      // 3. Mattress toss & handheld/gyro burst DSP refinement (trust-region anchored to manual value for strict idempotency)
      if (allowMotionThresholds) {
        val tossBursts = allBursts.filter { it.triggerEvent == SmartSleepEventType.MATTRESS_TOSS_RESET && it.samples.isNotEmpty() }
        if (settings.mattressTossThresholdMs2.learnEnabled && tossBursts.size >= MIN_BURSTS_FOR_SHAKE_FADE) {
          val tossPeaks = tossBursts.map(::extractPeakLinearAccel)
          val target =
            (median(tossPeaks) * TOSS_BURST_MARGIN).coerceIn(
              SleepTimerSettings.MIN_MATTRESS_TOSS_THRESHOLD_MS2,
              SleepTimerSettings.MAX_MATTRESS_TOSS_THRESHOLD_MS2,
            )
          val anchor = settings.mattressTossThresholdMs2.manualValue
          val current = currentState.mattressTossThresholdMs2 ?: anchor
          val bounded =
            target.coerceIn(
              anchor - TOSS_TRUST_RADIUS_MS2,
              anchor + TOSS_TRUST_RADIUS_MS2,
            )
          if (abs(bounded - current) >= 0.01f) {
            updated = updated.copy(mattressTossThresholdMs2 = bounded)
          }
        }

        val motionBursts =
          allBursts.filter {
            (
              it.triggerEvent == SmartSleepEventType.SCREEN_WAKE_RESCUE ||
                it.triggerEvent == SmartSleepEventType.HARDWARE_MOTION
            ) &&
              it.samples.isNotEmpty()
          }
        if (motionBursts.size >= MIN_BURSTS_FOR_SHAKE_FADE) {
          if (settings.handheldTremorRmsMs2.learnEnabled) {
            val rmsValues = motionBursts.map(::extractRmsLinearAccel).filter { it > 0f }
            if (rmsValues.size >= MIN_BURSTS_FOR_SHAKE_FADE) {
              val target =
                (median(rmsValues) * HANDHELD_BURST_MARGIN).coerceIn(
                  SleepTimerSettings.MIN_HANDHELD_TREMOR_RMS_MS2,
                  SleepTimerSettings.MAX_HANDHELD_TREMOR_RMS_MS2,
                )
              val anchor = settings.handheldTremorRmsMs2.manualValue
              val current = currentState.handheldTremorRmsMs2 ?: anchor
              val bounded =
                target.coerceIn(
                  anchor - HANDHELD_TRUST_RADIUS_MS2,
                  anchor + HANDHELD_TRUST_RADIUS_MS2,
                )
              if (abs(bounded - current) >= 0.01f) {
                updated = updated.copy(handheldTremorRmsMs2 = bounded)
              }
            }
          }
          if (settings.gyroHandheldThresholdRadS.learnEnabled) {
            val gyroRmsValues = motionBursts.map(::extractRmsGyro).filter { it > 0f }
            if (gyroRmsValues.size >= MIN_BURSTS_FOR_SHAKE_FADE) {
              val target =
                (median(gyroRmsValues) * HANDHELD_BURST_MARGIN).coerceIn(
                  SleepTimerSettings.MIN_GYRO_HANDHELD_THRESHOLD_RAD_S,
                  SleepTimerSettings.MAX_GYRO_HANDHELD_THRESHOLD_RAD_S,
                )
              val anchor = settings.gyroHandheldThresholdRadS.manualValue
              val current = currentState.gyroHandheldThresholdRadS ?: anchor
              val bounded =
                target.coerceIn(
                  anchor - GYRO_TRUST_RADIUS_RAD_S,
                  anchor + GYRO_TRUST_RADIUS_RAD_S,
                )
              if (abs(bounded - current) >= 0.002f) {
                updated = updated.copy(gyroHandheldThresholdRadS = bounded)
              }
            }
          }
        }
      }

      return updated.clamped()
    }

    private fun extractFadeRescueLatenciesSeconds(sessions: List<ReplayableSessionRecord>): List<Float> {
      val latencies = ArrayList<Float>()
      for (session in sessions) {
        var activeFadeStartMs: Long? = null
        for (event in session.events.sortedBy { it.elapsedMs }) {
          when (event.type) {
            SmartSleepEventType.CANARY_FADE_START -> {
              activeFadeStartMs = event.elapsedMs
            }

            SmartSleepEventType.SHAKE_RESCUE,
            SmartSleepEventType.EARBUD_RESCUE_TAP,
            SmartSleepEventType.SCREEN_WAKE_RESCUE,
            SmartSleepEventType.VOLUME_RESCUE,
            -> {
              val start = activeFadeStartMs
              if (start != null && event.elapsedMs >= start) {
                val sec = (event.elapsedMs - start) / 1000f
                if (sec in 1f..180f) {
                  latencies.add(sec)
                }
              }
              activeFadeStartMs = null
            }

            else -> {}
          }
        }
      }
      return latencies
    }

    private fun extractSecondHighestPeakIn600ms(burst: ImuBurstWindow): Float? {
      val mags = extractLinearAccelMagnitudes(burst)
      if (mags.size < 2) return null
      var elapsed = 0L
      val times = LongArray(mags.size)
      for (i in mags.indices) {
        if (i > 0) elapsed += burst.samples[i].dtMs.coerceAtLeast(1)
        times[i] = elapsed
      }
      var bestSecondPeak = 0f
      for (i in mags.indices) {
        var max1 = 0f
        var max2 = 0f
        val startT = times[i]
        var j = i
        while (j < mags.size && times[j] - startT <= ShakeDetector.SHAKE_WINDOW_MS) {
          val v = mags[j]
          if (v >= max1) {
            max2 = max1
            max1 = v
          } else if (v > max2) {
            max2 = v
          }
          j++
        }
        if (max2 > bestSecondPeak) {
          bestSecondPeak = max2
        }
      }
      return bestSecondPeak.takeIf { it > 0f }
    }

    private fun extractPeakLinearAccel(burst: ImuBurstWindow): Float {
      val mags = extractLinearAccelMagnitudes(burst)
      var maxVal = 0f
      for (m in mags) {
        if (m > maxVal) maxVal = m
      }
      return maxVal
    }

    private fun extractRmsLinearAccel(burst: ImuBurstWindow): Float {
      val mags = extractLinearAccelMagnitudes(burst)
      if (mags.isEmpty()) return 0f
      var sumSq = 0.0
      for (m in mags) {
        sumSq += m * m
      }
      return sqrt(sumSq / mags.size).toFloat()
    }

    private fun extractRmsGyro(burst: ImuBurstWindow): Float {
      if (burst.samples.isEmpty()) return 0f
      var sumSq = 0.0
      for (s in burst.samples) {
        val wx = s.wxMradS / 1000f
        val wy = s.wyMradS / 1000f
        val wz = s.wzMradS / 1000f
        sumSq += wx * wx + wy * wy + wz * wz
      }
      return sqrt(sumSq / burst.samples.size).toFloat()
    }

    private fun extractLinearAccelMagnitudes(burst: ImuBurstWindow): FloatArray {
      val samples = burst.samples
      val n = samples.size
      if (n == 0) return FloatArray(0)
      val rawMags = FloatArray(n)
      for (i in 0 until n) {
        val s = samples[i]
        val ax = s.axMmS2 / 1000f
        val ay = s.ayMmS2 / 1000f
        val az = s.azMmS2 / 1000f
        rawMags[i] = sqrt(ax * ax + ay * ay + az * az)
      }
      // Auto-detect raw gravity-inclusive samples vs pre-filtered linear accel
      val sortedMags = rawMags.sortedArray()
      val medMag = sortedMags[n / 2]
      if (medMag in RAW_GRAVITY_MIN_MS2..RAW_GRAVITY_MAX_MS2) {
        val filter = HighPassGravityFilter()
        val filtered = FloatArray(n)
        for (i in 0 until n) {
          val s = samples[i]
          filtered[i] = filter.filter(s.axMmS2 / 1000f, s.ayMmS2 / 1000f, s.azMmS2 / 1000f).magnitude
        }
        return filtered
      }
      return rawMags
    }

    private fun evaluateAllSessions(
      engine: SmartSleepScoreEngine,
      prepared: List<PreparedSession>,
      resolved: ResolvedSmartSleepThresholds,
      localGroundPressureHpa: Float?,
      sessionLossesOut: DoubleArray,
      totalWeight: Double,
      settings: SleepTimerSettings,
      candidateState: SmartSleepLearnedState,
    ): Double {
      var weightedSum = 0.0
      for (i in prepared.indices) {
        val s = prepared[i]
        val loss = s.recencyWeight * simulateSessionLoss(engine, s, resolved, localGroundPressureHpa)
        sessionLossesOut[i] = loss
        weightedSum += loss
      }
      val dataLoss = weightedSum / totalWeight
      val priorLoss = computeL2PriorLoss(settings, candidateState, totalWeight)
      return dataLoss + priorLoss
    }

    private fun evaluateAffectedSessions(
      engine: SmartSleepScoreEngine,
      prepared: List<PreparedSession>,
      key: SmartSleepThresholdKey,
      resolved: ResolvedSmartSleepThresholds,
      localGroundPressureHpa: Float?,
      baselineLosses: DoubleArray,
      trialLossesOut: DoubleArray,
      totalWeight: Double,
      settings: SleepTimerSettings,
      candidateState: SmartSleepLearnedState,
    ): Double {
      var weightedSum = 0.0
      for (i in prepared.indices) {
        val s = prepared[i]
        val loss =
          if (s.isAffectedBy(key)) {
            s.recencyWeight * simulateSessionLoss(engine, s, resolved, localGroundPressureHpa)
          } else {
            baselineLosses[i]
          }
        trialLossesOut[i] = loss
        weightedSum += loss
      }
      val dataLoss = weightedSum / totalWeight
      val priorLoss = computeL2PriorLoss(settings, candidateState, totalWeight)
      return dataLoss + priorLoss
    }

    private fun simulateSessionLoss(
      engine: SmartSleepScoreEngine,
      session: PreparedSession,
      resolved: ResolvedSmartSleepThresholds,
      localGroundPressureHpa: Float?,
    ): Double {
      engine.resetForReplay(
        resolved = resolved,
        activationSource = session.activationSource,
        localGroundPressureHpa = localGroundPressureHpa,
      )

      val n = session.segmentCount
      val tossThreshold = resolved.mattressTossThresholdMs2
      val tossRmsFloor = tossThreshold * 0.4f
      val handheldRms = resolved.handheldTremorRmsMs2
      var triggeredElapsedMs: Long? = null

      var i = 0
      while (i < n) {
        val accelRms3s = session.linearAccelRms3s[i]
        val accelPeak = session.linearAccelPeak[i]
        val accelRms1s = session.linearAccelRms1s[i]
        val tossSustained =
          !session.screenInteractive[i] &&
            accelRms3s <= handheldRms &&
            accelPeak >= tossThreshold &&
            accelRms1s >= tossRmsFloor

        val triggerMs =
          engine.evaluateConstantRun(
            startElapsedMs = session.elapsedMs[i],
            stepDtMs = session.segmentStepDtMs[i],
            stepCount = session.segmentStepCount[i],
            localMinuteOfDay = session.localMinuteOfDay[i],
            screenInteractive = session.screenInteractive[i],
            linearAccelRms3s = accelRms3s,
            linearAccelP9560s = session.linearAccelP9560s[i],
            linearAccelPeak = accelPeak,
            mattressTossSustained = tossSustained,
            gyroRms3sRadS = session.gyroRms3s[i],
            lux = session.lux[i],
            chargingTypeOrdinal = session.chargingTypeOrdinal[i],
            isDndActive = session.dndActive[i],
            hoursUntilNextWakeAlarm = session.hoursUntilNextAlarm[i],
            isFaceDown = session.isFaceDown[i],
            volumeFraction = session.volumeFraction[i],
            screenBrightness = session.screenBrightness[i],
            minutesSinceLastUnlock = session.minutesSinceUnlock[i],
            networkTransportOrdinal = session.networkTransportOrdinal[i],
            airplaneMode = session.airplaneMode[i],
            pressureHpa = session.pressureHpa[i],
            inCarMode = session.inCarMode[i],
            hasLocationPermission = session.hasLocationPermission[i],
            speedKmh = session.speedKmh[i],
            audioRouteOrdinal = session.audioRouteOrdinal[i],
            stepsInLast10s = session.stepsInLast10s[i],
            hardwareStationary = false,
          )

        if (triggerMs != Long.MIN_VALUE) {
          triggeredElapsedMs = triggerMs
          break
        }
        i++
      }

      return computeSessionCounterfactualLoss(
        triggeredElapsedMs = triggeredElapsedMs,
        sessionEndElapsedMs = session.endElapsedMs,
        outcomeType = session.outcomeType,
        inferredTrueSleepElapsedMs = session.inferredTrueSleepElapsedMs,
        awakeRescueElapsedMsList = session.awakeRescueElapsedMsList,
        maxAwakeRescueMs = session.maxAwakeRescueMs,
      )
    }

    private fun computeSessionCounterfactualLoss(
      triggeredElapsedMs: Long?,
      sessionEndElapsedMs: Long,
      outcomeType: SmartSleepOutcomeType,
      inferredTrueSleepElapsedMs: Long?,
      awakeRescueElapsedMsList: LongArray,
      maxAwakeRescueMs: Long,
    ): Double {
      var loss = 0.0

      // 3.0x premature-trigger penalty whenever simulated fade fires at or before any confirmed-awake
      // rescue timestamp. The latest rescue receives a 3-minute safety buffer capped strictly below
      // inferred sleep onset (when sleep occurs after the rescue) and never shrunk below rescueMs.
      if (triggeredElapsedMs != null && awakeRescueElapsedMsList.isNotEmpty()) {
        for (rescueMs in awakeRescueElapsedMsList) {
          val rescueFloorMs =
            if (rescueMs == maxAwakeRescueMs) {
              when {
                inferredTrueSleepElapsedMs == null -> {
                  rescueMs + AWAKE_RESCUE_MARGIN_MS
                }

                inferredTrueSleepElapsedMs > rescueMs -> {
                  minOf(
                    rescueMs + AWAKE_RESCUE_MARGIN_MS,
                    (inferredTrueSleepElapsedMs - 1L).coerceAtLeast(rescueMs),
                  )
                }

                else -> {
                  rescueMs
                }
              }
            } else {
              rescueMs
            }
          if (triggeredElapsedMs <= rescueFloorMs) {
            val earlyMinutes = (rescueFloorMs - triggeredElapsedMs) / MILLIS_PER_MINUTE
            loss += PREMATURE_ASYMMETRY_WEIGHT * (huberLoss(earlyMinutes) + PREMATURE_RESCUE_BASE_PENALTY)
          }
        }
        if (outcomeType == SmartSleepOutcomeType.DAYTIME_AWAKE_CALIBRATION && inferredTrueSleepElapsedMs == null) {
          val earlyMinutes = (sessionEndElapsedMs - triggeredElapsedMs).coerceAtLeast(0L) / MILLIS_PER_MINUTE
          loss += PREMATURE_ASYMMETRY_WEIGHT * (huberLoss(earlyMinutes) + PREMATURE_RESCUE_BASE_PENALTY)
        }
      }

      if (inferredTrueSleepElapsedMs != null) {
        val effectiveSimMs =
          triggeredElapsedMs ?: (sessionEndElapsedMs + UNTRIGGERED_PENALTY_MS)
        val deltaMinutes = (effectiveSimMs - inferredTrueSleepElapsedMs) / MILLIS_PER_MINUTE
        loss +=
          if (deltaMinutes < 0.0) {
            PREMATURE_ASYMMETRY_WEIGHT * huberLoss(-deltaMinutes)
          } else {
            huberLoss(deltaMinutes)
          }
      }

      return loss
    }

    private fun huberLoss(errorMinutes: Double): Double {
      val r = abs(errorMinutes)
      return if (r <= HUBER_DELTA_MINUTES) {
        0.5 * r * r
      } else {
        HUBER_DELTA_MINUTES * (r - 0.5 * HUBER_DELTA_MINUTES)
      }
    }

    private fun computeL2PriorLoss(
      settings: SleepTimerSettings,
      state: SmartSleepLearnedState,
      totalWeight: Double,
    ): Double {
      var sumSq = 0.0

      fun addTerm(
        learned: Float?,
        manual: Float,
        scale: Float,
      ) {
        if (learned != null && learned.isFinite()) {
          val z = (learned - manual) / scale
          sumSq += z * z
        }
      }

      addTerm(state.nightstandBaseMinutes?.toFloat(), settings.nightstandBaseMinutes.manualValue.toFloat(), 20f)
      addTerm(state.mattressStillnessMinutes?.toFloat(), settings.mattressStillnessMinutes.manualValue.toFloat(), 15f)
      addTerm(state.darkLuxThreshold, settings.darkLuxThreshold.manualValue, 6f)
      addTerm(state.brightLuxThreshold, settings.brightLuxThreshold.manualValue, 40f)
      addTerm(state.quietVolumeThreshold, settings.quietVolumeThreshold.manualValue, 0.15f)
      addTerm(state.dimScreenThreshold, settings.dimScreenThreshold.manualValue, 0.10f)
      addTerm(state.alarmProximityMaxHours?.toFloat(), settings.alarmProximityMaxHours.manualValue.toFloat(), 3f)
      addTerm(state.lockDurationRampMinutes?.toFloat(), settings.lockDurationRampMinutes.manualValue.toFloat(), 10f)
      addTerm(state.speedThresholdKmh, settings.speedThresholdKmh.manualValue, 15f)
      addTerm(state.cabinPressureThresholdHpa, settings.cabinPressureThresholdHpa.manualValue, 40f)
      addTerm(state.darkLuxBoost, settings.darkLuxBoost.manualValue, 0.35f)
      addTerm(state.brightLuxSlowdown, settings.brightLuxSlowdown.manualValue, 0.25f)
      addTerm(state.circadianNightBoost, settings.circadianNightBoost.manualValue, 0.35f)
      addTerm(state.daytimeSlowdown, settings.daytimeSlowdown.manualValue, 0.25f)
      addTerm(state.chargingBoost, settings.chargingBoost.manualValue, 0.35f)
      addTerm(state.dndBoost, settings.dndBoost.manualValue, 0.35f)
      addTerm(state.nextAlarmBoost, settings.nextAlarmBoost.manualValue, 0.35f)
      addTerm(state.faceDownBoost, settings.faceDownBoost.manualValue, 0.35f)
      addTerm(state.quietDimBoost, settings.quietDimBoost.manualValue, 0.35f)
      addTerm(state.lockDurationBoost, settings.lockDurationBoost.manualValue, 0.35f)
      addTerm(state.wifiFlightBoost, settings.wifiFlightBoost.manualValue, 0.35f)
      addTerm(state.cellularSlowdown, settings.cellularSlowdown.manualValue, 0.25f)
      addTerm(state.bluetoothAudioBoost, settings.bluetoothAudioBoost.manualValue, 0.35f)
      addTerm(state.speakerLoudSlowdown, settings.speakerLoudSlowdown.manualValue, 0.25f)

      return (L2_PRIOR_LAMBDA / (totalWeight + 1.0)) * sumSq
    }

    private fun calibrateLocalGroundPressure(
      currentGroundHpa: Float?,
      sessions: List<ReplayableSessionRecord>,
    ): Float? {
      var ground = currentGroundHpa?.takeIf { it.isFinite() }
      val ordered = sessions.sortedBy { it.manifest.startedAtEpochMs }
      for (session in ordered) {
        val validPressures = ArrayList<Float>()
        for (f in session.frames1Hz) {
          val p = f.pressureHpa ?: continue
          if (
            SmartSleepOnlineLearner.isValidGroundPressureSample(
              pressureHpa = p,
              airplaneMode = f.airplaneMode,
              networkTransport = f.networkTransport,
              speedKmh = f.speedKmh,
            )
          ) {
            validPressures.add(p)
          }
        }
        if (validPressures.isNotEmpty()) {
          val sessionMedian = median(validPressures)
          ground =
            if (ground == null) {
              sessionMedian
            } else {
              val updated = ground + SmartSleepOnlineLearner.DEFAULT_EMA_ALPHA * (sessionMedian - ground)
              if (updated.isFinite()) updated else ground
            }
        }
      }
      return ground?.takeIf { it.isFinite() }?.coerceIn(
        SmartSleepLearnedState.MIN_GROUND_PRESSURE_HPA,
        SmartSleepLearnedState.MAX_GROUND_PRESSURE_HPA,
      )
    }

    private fun maxDarkLuxForSettings(settings: SleepTimerSettings): Float =
      if (!settings.brightLuxThreshold.learnEnabled) {
        minOf(
          SleepTimerSettings.MAX_DARK_LUX_THRESHOLD,
          settings.brightLuxThreshold.manualValue / SleepTimerSettings.BRIGHT_TO_DARK_LUX_MIN_RATIO,
        ).coerceAtLeast(SleepTimerSettings.MIN_DARK_LUX_THRESHOLD)
      } else {
        SleepTimerSettings.MAX_DARK_LUX_THRESHOLD
      }

    private fun capCoupledDarkLux(
      settings: SleepTimerSettings,
      state: SmartSleepLearnedState,
    ): SmartSleepLearnedState {
      if (settings.brightLuxThreshold.learnEnabled || !settings.darkLuxThreshold.learnEnabled) {
        return state
      }
      val currentDark = state.darkLuxThreshold ?: return state
      val maxDarkLux = maxDarkLuxForSettings(settings)
      return if (currentDark > maxDarkLux) state.copy(darkLuxThreshold = maxDarkLux) else state
    }

    private fun prepareSession(
      record: ReplayableSessionRecord,
      nowEpochMs: Long,
      resolved: ResolvedSmartSleepThresholds,
    ): PreparedSession? {
      val activationStartMs =
        if (record.manifest.smartTimerActive) {
          record.manifest.smartTimerActivatedElapsedMs?.coerceAtLeast(0L) ?: 0L
        } else {
          0L
        }
      val frames =
        if (activationStartMs > 0L) {
          record.frames1Hz.filter { it.elapsedMs >= activationStartMs }
        } else {
          record.frames1Hz
        }
      if (frames.isEmpty()) return null
      val n = frames.size
      val label = record.manifest.outcomeLabel!!

      val rawSteps10s = IntArray(n)
      var windowStart = 0
      var rollingSteps = 0
      var signalMask = 0L

      for (i in 0 until n) {
        val f = frames[i]
        rollingSteps += f.stepCountDelta.coerceAtLeast(0)
        while (windowStart < i && f.elapsedMs - frames[windowStart].elapsedMs > STEP_WINDOW_MS) {
          rollingSteps -= frames[windowStart].stepCountDelta.coerceAtLeast(0)
          windowStart++
        }
        rawSteps10s[i] = rollingSteps

        val luxVal = f.lux
        if (luxVal != null && luxVal.isFinite() && luxVal >= 0f) {
          if (luxVal <= SleepTimerSettings.MAX_DARK_LUX_THRESHOLD) {
            signalMask = signalMask or MASK_DARK_LUX
          }
          if (luxVal >= SleepTimerSettings.MIN_BRIGHT_LUX_THRESHOLD) {
            signalMask = signalMask or MASK_BRIGHT_LUX
          }
        }
        if (f.gyroRms3s != null) signalMask = signalMask or MASK_GYRO
        if (f.chargingTypeOrdinal != 0) signalMask = signalMask or MASK_CHARGING
        if (f.dndActive) signalMask = signalMask or MASK_DND
        if (f.minutesToNextAlarm != null) signalMask = signalMask or MASK_ALARM
        if (f.isFaceDown) signalMask = signalMask or MASK_FACE_DOWN
        if (f.volumeFraction <= SleepTimerSettings.MAX_QUIET_VOLUME_THRESHOLD) signalMask = signalMask or MASK_QUIET_VOL
        if (f.screenBrightness != null) signalMask = signalMask or MASK_BRIGHTNESS
        if (f.secondsSinceUnlock > 0) signalMask = signalMask or MASK_LOCK_RAMP
        if (
          f.networkTransport == NetworkTransport.WIFI ||
          f.airplaneMode ||
          f.pressureHpa != null ||
          (f.speedKmh != null && f.speedKmh.isFinite() && f.speedKmh > TravelContextRules.FLIGHT_SPEED_THRESHOLD_KMH)
        ) {
          signalMask = signalMask or MASK_WIFI_FLIGHT
        }
        if (f.networkTransport == NetworkTransport.CELLULAR) signalMask = signalMask or MASK_CELLULAR
        if (
          f.audioRoute == AudioOutputRoute.BLUETOOTH_EARBUDS_A2DP ||
          f.audioRoute == AudioOutputRoute.BLUETOOTH_BLE ||
          f.audioRoute == AudioOutputRoute.WIRED_HEADSET ||
          f.audioRoute == AudioOutputRoute.USB_AUDIO
        ) {
          signalMask = signalMask or MASK_BLUETOOTH_AUDIO
        }
        if (
          f.audioRoute == AudioOutputRoute.BUILTIN_SPEAKER &&
          f.volumeFraction >= SmartSleepScoreEngine.LOUD_SPEAKER_VOLUME_THRESHOLD
        ) {
          signalMask = signalMask or MASK_SPEAKER_LOUD
        }
        if (f.linearAccelPeak >= SleepTimerSettings.MIN_MATTRESS_TOSS_THRESHOLD_MS2) {
          signalMask = signalMask or MASK_MATTRESS
        }
        if (f.linearAccelRms3s >= SleepTimerSettings.MIN_HANDHELD_TREMOR_RMS_MS2) {
          signalMask = signalMask or MASK_HANDHELD
        }
        if (f.inCarMode || f.speedKmh != null) signalMask = signalMask or MASK_DRIVING
        if (f.pressureHpa != null) signalMask = signalMask or MASK_PRESSURE
        if (resolved.scheduleEnabled) {
          if (resolved.isCoreNight(f.localMinuteOfDay)) {
            signalMask = signalMask or MASK_CORE_NIGHT
          }
          if (!resolved.isWithinSchedule(f.localMinuteOfDay)) {
            signalMask = signalMask or MASK_DAYTIME
          }
        }
      }

      // Exact run-length coalescing of consecutive identical sensor frames
      val segmentIndices = IntArray(n)
      val segmentCounts = IntArray(n)
      val segmentDts = LongArray(n)
      var segCount = 0
      var i = 0
      while (i < n) {
        val startIdx = i
        var runLen = 1
        var runDtMs = 0L
        while (i + 1 < n) {
          val curr = frames[i]
          val next = frames[i + 1]
          val dtMs = next.elapsedMs - curr.elapsedMs
          val dtCompatible =
            dtMs in 1L..MAX_MERGE_DT_MS && (runLen == 1 || dtMs == runDtMs)
          if (
            dtCompatible &&
            rawSteps10s[i + 1] == rawSteps10s[i] &&
            sameReplaySignals(curr, next)
          ) {
            if (runLen == 1) runDtMs = dtMs
            runLen++
            i++
          } else {
            break
          }
        }
        segmentIndices[segCount] = startIdx
        segmentCounts[segCount] = runLen
        segmentDts[segCount] = runDtMs
        segCount++
        i++
      }

      val elapsedMs = LongArray(segCount)
      val segmentStepCount = IntArray(segCount)
      val segmentStepDtMs = LongArray(segCount)
      val localMinuteOfDay = IntArray(segCount)
      val screenInteractive = BooleanArray(segCount)
      val linearAccelRms1s = FloatArray(segCount)
      val linearAccelRms3s = FloatArray(segCount)
      val linearAccelP9560s = FloatArray(segCount)
      val linearAccelPeak = FloatArray(segCount)
      val gyroRms3s = FloatArray(segCount)
      val lux = FloatArray(segCount)
      val chargingTypeOrdinal = IntArray(segCount)
      val dndActive = BooleanArray(segCount)
      val hoursUntilNextAlarm = FloatArray(segCount)
      val isFaceDown = BooleanArray(segCount)
      val volumeFraction = FloatArray(segCount)
      val screenBrightness = FloatArray(segCount)
      val minutesSinceUnlock = FloatArray(segCount)
      val networkTransportOrdinal = IntArray(segCount)
      val airplaneMode = BooleanArray(segCount)
      val pressureHpa = FloatArray(segCount)
      val inCarMode = BooleanArray(segCount)
      val hasLocationPermission = BooleanArray(segCount)
      val speedKmh = FloatArray(segCount)
      val audioRouteOrdinal = IntArray(segCount)
      val stepsInLast10s = IntArray(segCount)

      for (s in 0 until segCount) {
        val idx = segmentIndices[s]
        val f = frames[idx]
        elapsedMs[s] = f.elapsedMs
        segmentStepCount[s] = segmentCounts[s]
        segmentStepDtMs[s] = segmentDts[s]
        localMinuteOfDay[s] = f.localMinuteOfDay
        screenInteractive[s] = f.screenInteractive
        linearAccelRms1s[s] = f.linearAccelRms1s
        linearAccelRms3s[s] = f.linearAccelRms3s
        linearAccelP9560s[s] = f.linearAccelP9560s
        linearAccelPeak[s] = f.linearAccelPeak
        gyroRms3s[s] = f.gyroRms3s ?: Float.NaN
        lux[s] = f.lux ?: Float.NaN
        chargingTypeOrdinal[s] = f.chargingTypeOrdinal
        dndActive[s] = f.dndActive
        hoursUntilNextAlarm[s] = f.minutesToNextAlarm?.let { it / 60f } ?: Float.NaN
        isFaceDown[s] = f.isFaceDown
        volumeFraction[s] = f.volumeFraction
        screenBrightness[s] = f.screenBrightness ?: Float.NaN
        minutesSinceUnlock[s] = f.secondsSinceUnlock / 60f
        networkTransportOrdinal[s] = f.networkTransport.ordinal
        airplaneMode[s] = f.airplaneMode
        pressureHpa[s] = f.pressureHpa ?: Float.NaN
        inCarMode[s] = f.inCarMode
        hasLocationPermission[s] = f.speedKmh != null
        speedKmh[s] = f.speedKmh ?: Float.NaN
        audioRouteOrdinal[s] = f.audioRoute.ordinal
        stepsInLast10s[s] = rawSteps10s[idx]
      }

      val sessionEpochMs =
        label.closedAtEpochMs.takeIf { it > 0L }
          ?: record.manifest.endedAtEpochMs
          ?: record.manifest.startedAtEpochMs
      val ageDays = ((nowEpochMs - sessionEpochMs).coerceAtLeast(0L) / MILLIS_PER_DAY).coerceAtMost(MAX_AGE_DAYS)
      val recencyWeight = RECENCY_DECAY.pow(ageDays)

      val uniqueRescues = label.awakeRescueElapsedMsList.distinct().toLongArray()
      val maxRescueMs = uniqueRescues.maxOrNull() ?: Long.MIN_VALUE

      return PreparedSession(
        segmentCount = segCount,
        activationSource = record.manifest.activationSource ?: TimerActivationSource.MANUAL,
        recencyWeight = recencyWeight,
        outcomeType = label.outcomeType,
        inferredTrueSleepElapsedMs = label.inferredTrueSleepElapsedMs,
        awakeRescueElapsedMsList = uniqueRescues,
        maxAwakeRescueMs = maxRescueMs,
        endElapsedMs = frames[n - 1].elapsedMs,
        signalMask = signalMask,
        elapsedMs = elapsedMs,
        segmentStepCount = segmentStepCount,
        segmentStepDtMs = segmentStepDtMs,
        localMinuteOfDay = localMinuteOfDay,
        screenInteractive = screenInteractive,
        linearAccelRms1s = linearAccelRms1s,
        linearAccelRms3s = linearAccelRms3s,
        linearAccelP9560s = linearAccelP9560s,
        linearAccelPeak = linearAccelPeak,
        gyroRms3s = gyroRms3s,
        lux = lux,
        chargingTypeOrdinal = chargingTypeOrdinal,
        dndActive = dndActive,
        hoursUntilNextAlarm = hoursUntilNextAlarm,
        isFaceDown = isFaceDown,
        volumeFraction = volumeFraction,
        screenBrightness = screenBrightness,
        minutesSinceUnlock = minutesSinceUnlock,
        networkTransportOrdinal = networkTransportOrdinal,
        airplaneMode = airplaneMode,
        pressureHpa = pressureHpa,
        inCarMode = inCarMode,
        hasLocationPermission = hasLocationPermission,
        speedKmh = speedKmh,
        audioRouteOrdinal = audioRouteOrdinal,
        stepsInLast10s = stepsInLast10s,
      )
    }

    private fun sameReplaySignals(
      a: TelemetryFrame1Hz,
      b: TelemetryFrame1Hz,
    ): Boolean =
      a.localMinuteOfDay == b.localMinuteOfDay &&
        a.screenInteractive == b.screenInteractive &&
        a.linearAccelRms1s == b.linearAccelRms1s &&
        a.linearAccelRms3s == b.linearAccelRms3s &&
        a.linearAccelP9560s == b.linearAccelP9560s &&
        a.linearAccelPeak == b.linearAccelPeak &&
        a.gyroRms3s == b.gyroRms3s &&
        a.lux == b.lux &&
        a.chargingTypeOrdinal == b.chargingTypeOrdinal &&
        a.dndActive == b.dndActive &&
        a.minutesToNextAlarm == b.minutesToNextAlarm &&
        a.isFaceDown == b.isFaceDown &&
        a.volumeFraction == b.volumeFraction &&
        a.screenBrightness == b.screenBrightness &&
        a.secondsSinceUnlock == b.secondsSinceUnlock &&
        a.networkTransport == b.networkTransport &&
        a.airplaneMode == b.airplaneMode &&
        a.pressureHpa == b.pressureHpa &&
        a.inCarMode == b.inCarMode &&
        a.speedKmh == b.speedKmh &&
        a.audioRoute == b.audioRoute

    private fun trustRegionScale(sessionsCount: Int): Float =
      when {
        sessionsCount >= 12 -> 1.0f
        sessionsCount >= 6 -> 0.75f
        else -> 0.45f
      }

    private fun knobSpec(
      settings: SleepTimerSettings,
      baseline: SmartSleepLearnedState,
      key: SmartSleepThresholdKey,
      trustScale: Float,
    ): KnobSpec? {
      val anchor = getKnobValue(settings, baseline, key)
      return when (key) {
        SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_NIGHTSTAND_BASE_MINUTES.toFloat(),
            max = SleepTimerSettings.MAX_NIGHTSTAND_BASE_MINUTES.toFloat(),
            radius = 30f * trustScale,
            baseStep = 8f,
            minStep = 1f,
            isInt = true,
          )
        }

        SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_MATTRESS_STILLNESS_MINUTES.toFloat(),
            max = SleepTimerSettings.MAX_MATTRESS_STILLNESS_MINUTES.toFloat(),
            radius = 20f * trustScale,
            baseStep = 6f,
            minStep = 1f,
            isInt = true,
          )
        }

        SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_MATTRESS_TOSS_THRESHOLD_MS2,
            max = SleepTimerSettings.MAX_MATTRESS_TOSS_THRESHOLD_MS2,
            radius = 0.40f * trustScale,
            baseStep = 0.12f,
            minStep = 0.02f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_HANDHELD_TREMOR_RMS_MS2,
            max = SleepTimerSettings.MAX_HANDHELD_TREMOR_RMS_MS2,
            radius = 0.45f * trustScale,
            baseStep = 0.15f,
            minStep = 0.02f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_GYRO_HANDHELD_THRESHOLD_RAD_S,
            max = SleepTimerSettings.MAX_GYRO_HANDHELD_THRESHOLD_RAD_S,
            radius = 0.10f * trustScale,
            baseStep = 0.03f,
            minStep = 0.005f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_DARK_LUX_THRESHOLD,
            max = maxDarkLuxForSettings(settings),
            radius = 10f * trustScale,
            baseStep = 3f,
            minStep = 0.5f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_BRIGHT_LUX_THRESHOLD,
            max = SleepTimerSettings.MAX_BRIGHT_LUX_THRESHOLD,
            radius = 60f * trustScale,
            baseStep = 15f,
            minStep = 2f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_QUIET_VOLUME_THRESHOLD,
            max = SleepTimerSettings.MAX_QUIET_VOLUME_THRESHOLD,
            radius = 0.20f * trustScale,
            baseStep = 0.08f,
            minStep = 0.02f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_DIM_SCREEN_THRESHOLD,
            max = SleepTimerSettings.MAX_DIM_SCREEN_THRESHOLD,
            radius = 0.15f * trustScale,
            baseStep = 0.05f,
            minStep = 0.01f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_ALARM_PROXIMITY_MAX_HOURS.toFloat(),
            max = SleepTimerSettings.MAX_ALARM_PROXIMITY_MAX_HOURS.toFloat(),
            radius = 4f * trustScale,
            baseStep = 2f,
            minStep = 1f,
            isInt = true,
          )
        }

        SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_LOCK_DURATION_RAMP_MINUTES.toFloat(),
            max = SleepTimerSettings.MAX_LOCK_DURATION_RAMP_MINUTES.toFloat(),
            radius = 15f * trustScale,
            baseStep = 5f,
            minStep = 1f,
            isInt = true,
          )
        }

        SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_SPEED_THRESHOLD_KMH,
            max = SleepTimerSettings.MAX_SPEED_THRESHOLD_KMH,
            radius = 15f * trustScale,
            baseStep = 5f,
            minStep = 1f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> {
          boundedSpec(
            anchor = anchor,
            min = SleepTimerSettings.MIN_CABIN_PRESSURE_THRESHOLD_HPA,
            max = SleepTimerSettings.MAX_CABIN_PRESSURE_THRESHOLD_HPA,
            radius = 50f * trustScale,
            baseStep = 15f,
            minStep = 5f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.DARK_LUX_BOOST,
        SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST,
        SmartSleepThresholdKey.CHARGING_BOOST,
        SmartSleepThresholdKey.DND_BOOST,
        SmartSleepThresholdKey.NEXT_ALARM_BOOST,
        SmartSleepThresholdKey.FACE_DOWN_BOOST,
        SmartSleepThresholdKey.QUIET_DIM_BOOST,
        SmartSleepThresholdKey.LOCK_DURATION_BOOST,
        SmartSleepThresholdKey.WIFI_FLIGHT_BOOST,
        SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST,
        -> {
          boundedSpec(
            anchor = anchor,
            min = SmartSleepLearnedState.MIN_BOOST_MULTIPLIER,
            max = SmartSleepLearnedState.MAX_BOOST_MULTIPLIER,
            radius = 0.50f * trustScale,
            baseStep = 0.15f,
            minStep = 0.02f,
            isInt = false,
          )
        }

        SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN,
        SmartSleepThresholdKey.DAYTIME_SLOWDOWN,
        SmartSleepThresholdKey.CELLULAR_SLOWDOWN,
        SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN,
        -> {
          boundedSpec(
            anchor = anchor,
            min = SmartSleepLearnedState.MIN_SLOWDOWN_MULTIPLIER,
            max = SmartSleepLearnedState.MAX_SLOWDOWN_MULTIPLIER,
            radius = 0.35f * trustScale,
            baseStep = 0.10f,
            minStep = 0.02f,
            isInt = false,
          )
        }

        else -> {
          null
        }
      }
    }

    private fun boundedSpec(
      anchor: Float,
      min: Float,
      max: Float,
      radius: Float,
      baseStep: Float,
      minStep: Float,
      isInt: Boolean,
    ): KnobSpec {
      val safeAnchor = anchor.coerceIn(min, max)
      return KnobSpec(
        min = maxOf(min, safeAnchor - radius),
        max = minOf(max, safeAnchor + radius),
        baseStep = baseStep,
        minStep = minStep,
        isInt = isInt,
      )
    }

    private fun snapValue(
      raw: Float,
      spec: KnobSpec,
    ): Float {
      val clamped = raw.coerceIn(spec.min, spec.max)
      return if (spec.isInt) clamped.roundToInt().toFloat().coerceIn(spec.min, spec.max) else clamped
    }

    private fun isLearnEnabled(
      settings: SleepTimerSettings,
      key: SmartSleepThresholdKey,
    ): Boolean =
      when (key) {
        SmartSleepThresholdKey.SCHEDULE_START_MINUTES -> settings.scheduleStartMinutes.learnEnabled
        SmartSleepThresholdKey.SCHEDULE_END_MINUTES -> settings.scheduleEndMinutes.learnEnabled
        SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> settings.nightstandBaseMinutes.learnEnabled
        SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> settings.mattressStillnessMinutes.learnEnabled
        SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> settings.mattressTossThresholdMs2.learnEnabled
        SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> settings.handheldTremorRmsMs2.learnEnabled
        SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> settings.gyroHandheldThresholdRadS.learnEnabled
        SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> settings.darkLuxThreshold.learnEnabled
        SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> settings.brightLuxThreshold.learnEnabled
        SmartSleepThresholdKey.CANARY_FADE_SECONDS -> settings.canaryFadeSeconds.learnEnabled
        SmartSleepThresholdKey.SHAKE_THRESHOLD_MS2 -> settings.shakeThresholdMs2.learnEnabled
        SmartSleepThresholdKey.EXTRA_PRE_FADE_REWIND_MINUTES -> settings.extraPreFadeRewindMinutes.learnEnabled
        SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> settings.quietVolumeThreshold.learnEnabled
        SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> settings.dimScreenThreshold.learnEnabled
        SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> settings.alarmProximityMaxHours.learnEnabled
        SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> settings.lockDurationRampMinutes.learnEnabled
        SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> settings.speedThresholdKmh.learnEnabled
        SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> settings.cabinPressureThresholdHpa.learnEnabled
        SmartSleepThresholdKey.DARK_LUX_BOOST -> settings.darkLuxBoost.isLearnActive
        SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> settings.brightLuxSlowdown.isLearnActive
        SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> settings.circadianNightBoost.isLearnActive
        SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> settings.daytimeSlowdown.isLearnActive
        SmartSleepThresholdKey.CHARGING_BOOST -> settings.chargingBoost.isLearnActive
        SmartSleepThresholdKey.DND_BOOST -> settings.dndBoost.isLearnActive
        SmartSleepThresholdKey.NEXT_ALARM_BOOST -> settings.nextAlarmBoost.isLearnActive
        SmartSleepThresholdKey.FACE_DOWN_BOOST -> settings.faceDownBoost.isLearnActive
        SmartSleepThresholdKey.QUIET_DIM_BOOST -> settings.quietDimBoost.isLearnActive
        SmartSleepThresholdKey.LOCK_DURATION_BOOST -> settings.lockDurationBoost.isLearnActive
        SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> settings.wifiFlightBoost.isLearnActive
        SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> settings.cellularSlowdown.isLearnActive
        SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> settings.bluetoothAudioBoost.isLearnActive
        SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> settings.speakerLoudSlowdown.isLearnActive
      }

    private fun getKnobValue(
      settings: SleepTimerSettings,
      state: SmartSleepLearnedState,
      key: SmartSleepThresholdKey,
    ): Float =
      when (key) {
        SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> {
          (state.nightstandBaseMinutes ?: settings.nightstandBaseMinutes.manualValue).toFloat()
        }

        SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> {
          (state.mattressStillnessMinutes ?: settings.mattressStillnessMinutes.manualValue).toFloat()
        }

        SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> {
          state.mattressTossThresholdMs2 ?: settings.mattressTossThresholdMs2.manualValue
        }

        SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> {
          state.handheldTremorRmsMs2 ?: settings.handheldTremorRmsMs2.manualValue
        }

        SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> {
          state.gyroHandheldThresholdRadS ?: settings.gyroHandheldThresholdRadS.manualValue
        }

        SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> {
          state.darkLuxThreshold ?: settings.darkLuxThreshold.manualValue
        }

        SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> {
          state.brightLuxThreshold ?: settings.brightLuxThreshold.manualValue
        }

        SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> {
          state.quietVolumeThreshold ?: settings.quietVolumeThreshold.manualValue
        }

        SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> {
          state.dimScreenThreshold ?: settings.dimScreenThreshold.manualValue
        }

        SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> {
          (state.alarmProximityMaxHours ?: settings.alarmProximityMaxHours.manualValue).toFloat()
        }

        SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> {
          (state.lockDurationRampMinutes ?: settings.lockDurationRampMinutes.manualValue).toFloat()
        }

        SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> {
          state.speedThresholdKmh ?: settings.speedThresholdKmh.manualValue
        }

        SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> {
          state.cabinPressureThresholdHpa ?: settings.cabinPressureThresholdHpa.manualValue
        }

        SmartSleepThresholdKey.DARK_LUX_BOOST -> {
          state.darkLuxBoost ?: settings.darkLuxBoost.manualValue
        }

        SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> {
          state.brightLuxSlowdown ?: settings.brightLuxSlowdown.manualValue
        }

        SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> {
          state.circadianNightBoost ?: settings.circadianNightBoost.manualValue
        }

        SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> {
          state.daytimeSlowdown ?: settings.daytimeSlowdown.manualValue
        }

        SmartSleepThresholdKey.CHARGING_BOOST -> {
          state.chargingBoost ?: settings.chargingBoost.manualValue
        }

        SmartSleepThresholdKey.DND_BOOST -> {
          state.dndBoost ?: settings.dndBoost.manualValue
        }

        SmartSleepThresholdKey.NEXT_ALARM_BOOST -> {
          state.nextAlarmBoost ?: settings.nextAlarmBoost.manualValue
        }

        SmartSleepThresholdKey.FACE_DOWN_BOOST -> {
          state.faceDownBoost ?: settings.faceDownBoost.manualValue
        }

        SmartSleepThresholdKey.QUIET_DIM_BOOST -> {
          state.quietDimBoost ?: settings.quietDimBoost.manualValue
        }

        SmartSleepThresholdKey.LOCK_DURATION_BOOST -> {
          state.lockDurationBoost ?: settings.lockDurationBoost.manualValue
        }

        SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> {
          state.wifiFlightBoost ?: settings.wifiFlightBoost.manualValue
        }

        SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> {
          state.cellularSlowdown ?: settings.cellularSlowdown.manualValue
        }

        SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> {
          state.bluetoothAudioBoost ?: settings.bluetoothAudioBoost.manualValue
        }

        SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> {
          state.speakerLoudSlowdown ?: settings.speakerLoudSlowdown.manualValue
        }

        else -> {
          0f
        }
      }

    private fun setKnobValue(
      state: SmartSleepLearnedState,
      key: SmartSleepThresholdKey,
      value: Float,
    ): SmartSleepLearnedState =
      when (key) {
        SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> state.copy(nightstandBaseMinutes = value.roundToInt())
        SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES -> state.copy(mattressStillnessMinutes = value.roundToInt())
        SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2 -> state.copy(mattressTossThresholdMs2 = value)
        SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> state.copy(handheldTremorRmsMs2 = value)
        SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> state.copy(gyroHandheldThresholdRadS = value)
        SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> state.copy(darkLuxThreshold = value)
        SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD -> state.copy(brightLuxThreshold = value)
        SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> state.copy(quietVolumeThreshold = value)
        SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> state.copy(dimScreenThreshold = value)
        SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS -> state.copy(alarmProximityMaxHours = value.roundToInt())
        SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES -> state.copy(lockDurationRampMinutes = value.roundToInt())
        SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> state.copy(speedThresholdKmh = value)
        SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> state.copy(cabinPressureThresholdHpa = value)
        SmartSleepThresholdKey.DARK_LUX_BOOST -> state.copy(darkLuxBoost = value)
        SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN -> state.copy(brightLuxSlowdown = value)
        SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> state.copy(circadianNightBoost = value)
        SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> state.copy(daytimeSlowdown = value)
        SmartSleepThresholdKey.CHARGING_BOOST -> state.copy(chargingBoost = value)
        SmartSleepThresholdKey.DND_BOOST -> state.copy(dndBoost = value)
        SmartSleepThresholdKey.NEXT_ALARM_BOOST -> state.copy(nextAlarmBoost = value)
        SmartSleepThresholdKey.FACE_DOWN_BOOST -> state.copy(faceDownBoost = value)
        SmartSleepThresholdKey.QUIET_DIM_BOOST -> state.copy(quietDimBoost = value)
        SmartSleepThresholdKey.LOCK_DURATION_BOOST -> state.copy(lockDurationBoost = value)
        SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> state.copy(wifiFlightBoost = value)
        SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> state.copy(cellularSlowdown = value)
        SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> state.copy(bluetoothAudioBoost = value)
        SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> state.copy(speakerLoudSlowdown = value)
        else -> state
      }

    private fun enforceImmutableDisabledKnobs(
      settings: SleepTimerSettings,
      original: SmartSleepLearnedState,
      updated: SmartSleepLearnedState,
    ): SmartSleepLearnedState =
      updated.copy(
        scheduleStartMinutes =
          if (settings.scheduleStartMinutes.learnEnabled) updated.scheduleStartMinutes else original.scheduleStartMinutes,
        scheduleEndMinutes =
          if (settings.scheduleEndMinutes.learnEnabled) updated.scheduleEndMinutes else original.scheduleEndMinutes,
        nightstandBaseMinutes =
          if (settings.nightstandBaseMinutes.learnEnabled) updated.nightstandBaseMinutes else original.nightstandBaseMinutes,
        mattressStillnessMinutes =
          if (settings.mattressStillnessMinutes.learnEnabled) updated.mattressStillnessMinutes else original.mattressStillnessMinutes,
        mattressTossThresholdMs2 =
          if (settings.mattressTossThresholdMs2.learnEnabled) updated.mattressTossThresholdMs2 else original.mattressTossThresholdMs2,
        handheldTremorRmsMs2 =
          if (settings.handheldTremorRmsMs2.learnEnabled) updated.handheldTremorRmsMs2 else original.handheldTremorRmsMs2,
        gyroHandheldThresholdRadS =
          if (settings.gyroHandheldThresholdRadS.learnEnabled) updated.gyroHandheldThresholdRadS else original.gyroHandheldThresholdRadS,
        darkLuxThreshold =
          if (settings.darkLuxThreshold.learnEnabled) updated.darkLuxThreshold else original.darkLuxThreshold,
        brightLuxThreshold =
          if (settings.brightLuxThreshold.learnEnabled) updated.brightLuxThreshold else original.brightLuxThreshold,
        canaryFadeSeconds =
          if (settings.canaryFadeSeconds.learnEnabled) updated.canaryFadeSeconds else original.canaryFadeSeconds,
        shakeThresholdMs2 =
          if (settings.shakeThresholdMs2.learnEnabled) updated.shakeThresholdMs2 else original.shakeThresholdMs2,
        extraPreFadeRewindMinutes =
          if (settings.extraPreFadeRewindMinutes.learnEnabled) updated.extraPreFadeRewindMinutes else original.extraPreFadeRewindMinutes,
        quietVolumeThreshold =
          if (settings.quietVolumeThreshold.learnEnabled) updated.quietVolumeThreshold else original.quietVolumeThreshold,
        dimScreenThreshold =
          if (settings.dimScreenThreshold.learnEnabled) updated.dimScreenThreshold else original.dimScreenThreshold,
        alarmProximityMaxHours =
          if (settings.alarmProximityMaxHours.learnEnabled) updated.alarmProximityMaxHours else original.alarmProximityMaxHours,
        lockDurationRampMinutes =
          if (settings.lockDurationRampMinutes.learnEnabled) updated.lockDurationRampMinutes else original.lockDurationRampMinutes,
        speedThresholdKmh =
          if (settings.speedThresholdKmh.learnEnabled) updated.speedThresholdKmh else original.speedThresholdKmh,
        cabinPressureThresholdHpa =
          if (settings.cabinPressureThresholdHpa.learnEnabled) updated.cabinPressureThresholdHpa else original.cabinPressureThresholdHpa,
        darkLuxBoost = if (settings.darkLuxBoost.isLearnActive) updated.darkLuxBoost else original.darkLuxBoost,
        brightLuxSlowdown =
          if (settings.brightLuxSlowdown.isLearnActive) updated.brightLuxSlowdown else original.brightLuxSlowdown,
        circadianNightBoost =
          if (settings.circadianNightBoost.isLearnActive) updated.circadianNightBoost else original.circadianNightBoost,
        daytimeSlowdown =
          if (settings.daytimeSlowdown.isLearnActive) updated.daytimeSlowdown else original.daytimeSlowdown,
        chargingBoost = if (settings.chargingBoost.isLearnActive) updated.chargingBoost else original.chargingBoost,
        dndBoost = if (settings.dndBoost.isLearnActive) updated.dndBoost else original.dndBoost,
        nextAlarmBoost = if (settings.nextAlarmBoost.isLearnActive) updated.nextAlarmBoost else original.nextAlarmBoost,
        faceDownBoost = if (settings.faceDownBoost.isLearnActive) updated.faceDownBoost else original.faceDownBoost,
        quietDimBoost = if (settings.quietDimBoost.isLearnActive) updated.quietDimBoost else original.quietDimBoost,
        lockDurationBoost =
          if (settings.lockDurationBoost.isLearnActive) updated.lockDurationBoost else original.lockDurationBoost,
        wifiFlightBoost = if (settings.wifiFlightBoost.isLearnActive) updated.wifiFlightBoost else original.wifiFlightBoost,
        cellularSlowdown =
          if (settings.cellularSlowdown.isLearnActive) updated.cellularSlowdown else original.cellularSlowdown,
        bluetoothAudioBoost =
          if (settings.bluetoothAudioBoost.isLearnActive) updated.bluetoothAudioBoost else original.bluetoothAudioBoost,
        speakerLoudSlowdown =
          if (settings.speakerLoudSlowdown.isLearnActive) updated.speakerLoudSlowdown else original.speakerLoudSlowdown,
      )

    private fun countChangedKnobs(
      settings: SleepTimerSettings,
      before: SmartSleepLearnedState,
      after: SmartSleepLearnedState,
    ): Int {
      var count = 0
      if (settings.scheduleStartMinutes.learnEnabled && before.scheduleStartMinutes != after.scheduleStartMinutes) count++
      if (settings.scheduleEndMinutes.learnEnabled && before.scheduleEndMinutes != after.scheduleEndMinutes) count++
      if (settings.nightstandBaseMinutes.learnEnabled && before.nightstandBaseMinutes != after.nightstandBaseMinutes) count++
      if (settings.mattressStillnessMinutes.learnEnabled && before.mattressStillnessMinutes != after.mattressStillnessMinutes) count++
      if (settings.mattressTossThresholdMs2.learnEnabled && before.mattressTossThresholdMs2 != after.mattressTossThresholdMs2) count++
      if (settings.handheldTremorRmsMs2.learnEnabled && before.handheldTremorRmsMs2 != after.handheldTremorRmsMs2) count++
      if (settings.gyroHandheldThresholdRadS.learnEnabled && before.gyroHandheldThresholdRadS != after.gyroHandheldThresholdRadS) count++
      if (settings.darkLuxThreshold.learnEnabled && before.darkLuxThreshold != after.darkLuxThreshold) count++
      if (settings.brightLuxThreshold.learnEnabled && before.brightLuxThreshold != after.brightLuxThreshold) count++
      if (settings.canaryFadeSeconds.learnEnabled && before.canaryFadeSeconds != after.canaryFadeSeconds) count++
      if (settings.shakeThresholdMs2.learnEnabled && before.shakeThresholdMs2 != after.shakeThresholdMs2) count++
      if (settings.extraPreFadeRewindMinutes.learnEnabled && before.extraPreFadeRewindMinutes != after.extraPreFadeRewindMinutes) count++
      if (settings.quietVolumeThreshold.learnEnabled && before.quietVolumeThreshold != after.quietVolumeThreshold) count++
      if (settings.dimScreenThreshold.learnEnabled && before.dimScreenThreshold != after.dimScreenThreshold) count++
      if (settings.alarmProximityMaxHours.learnEnabled && before.alarmProximityMaxHours != after.alarmProximityMaxHours) count++
      if (settings.lockDurationRampMinutes.learnEnabled && before.lockDurationRampMinutes != after.lockDurationRampMinutes) count++
      if (settings.speedThresholdKmh.learnEnabled && before.speedThresholdKmh != after.speedThresholdKmh) count++
      if (settings.cabinPressureThresholdHpa.learnEnabled && before.cabinPressureThresholdHpa != after.cabinPressureThresholdHpa) count++
      if (settings.darkLuxBoost.isLearnActive && before.darkLuxBoost != after.darkLuxBoost) count++
      if (settings.brightLuxSlowdown.isLearnActive && before.brightLuxSlowdown != after.brightLuxSlowdown) count++
      if (settings.circadianNightBoost.isLearnActive && before.circadianNightBoost != after.circadianNightBoost) count++
      if (settings.daytimeSlowdown.isLearnActive && before.daytimeSlowdown != after.daytimeSlowdown) count++
      if (settings.chargingBoost.isLearnActive && before.chargingBoost != after.chargingBoost) count++
      if (settings.dndBoost.isLearnActive && before.dndBoost != after.dndBoost) count++
      if (settings.nextAlarmBoost.isLearnActive && before.nextAlarmBoost != after.nextAlarmBoost) count++
      if (settings.faceDownBoost.isLearnActive && before.faceDownBoost != after.faceDownBoost) count++
      if (settings.quietDimBoost.isLearnActive && before.quietDimBoost != after.quietDimBoost) count++
      if (settings.lockDurationBoost.isLearnActive && before.lockDurationBoost != after.lockDurationBoost) count++
      if (settings.wifiFlightBoost.isLearnActive && before.wifiFlightBoost != after.wifiFlightBoost) count++
      if (settings.cellularSlowdown.isLearnActive && before.cellularSlowdown != after.cellularSlowdown) count++
      if (settings.bluetoothAudioBoost.isLearnActive && before.bluetoothAudioBoost != after.bluetoothAudioBoost) count++
      if (settings.speakerLoudSlowdown.isLearnActive && before.speakerLoudSlowdown != after.speakerLoudSlowdown) count++
      return count
    }

    private fun median(values: List<Float>): Float {
      val sorted = values.sorted()
      val mid = sorted.size / 2
      return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) * 0.5f
    }

    private data class KnobSpec(
      val min: Float,
      val max: Float,
      val baseStep: Float,
      val minStep: Float,
      val isInt: Boolean,
    )

    private class PreparedSession(
      val segmentCount: Int,
      val activationSource: TimerActivationSource,
      val recencyWeight: Double,
      val outcomeType: SmartSleepOutcomeType,
      val inferredTrueSleepElapsedMs: Long?,
      val awakeRescueElapsedMsList: LongArray,
      val maxAwakeRescueMs: Long,
      val endElapsedMs: Long,
      val signalMask: Long,
      val elapsedMs: LongArray,
      val segmentStepCount: IntArray,
      val segmentStepDtMs: LongArray,
      val localMinuteOfDay: IntArray,
      val screenInteractive: BooleanArray,
      val linearAccelRms1s: FloatArray,
      val linearAccelRms3s: FloatArray,
      val linearAccelP9560s: FloatArray,
      val linearAccelPeak: FloatArray,
      val gyroRms3s: FloatArray,
      val lux: FloatArray,
      val chargingTypeOrdinal: IntArray,
      val dndActive: BooleanArray,
      val hoursUntilNextAlarm: FloatArray,
      val isFaceDown: BooleanArray,
      val volumeFraction: FloatArray,
      val screenBrightness: FloatArray,
      val minutesSinceUnlock: FloatArray,
      val networkTransportOrdinal: IntArray,
      val airplaneMode: BooleanArray,
      val pressureHpa: FloatArray,
      val inCarMode: BooleanArray,
      val hasLocationPermission: BooleanArray,
      val speedKmh: FloatArray,
      val audioRouteOrdinal: IntArray,
      val stepsInLast10s: IntArray,
    ) {
      fun isAffectedBy(key: SmartSleepThresholdKey): Boolean =
        when (key) {
          SmartSleepThresholdKey.NIGHTSTAND_BASE_MINUTES -> true

          SmartSleepThresholdKey.MATTRESS_STILLNESS_MINUTES,
          SmartSleepThresholdKey.MATTRESS_TOSS_THRESHOLD_MS2,
          -> (signalMask and MASK_MATTRESS) != 0L

          SmartSleepThresholdKey.HANDHELD_TREMOR_RMS_MS2 -> (signalMask and MASK_HANDHELD) != 0L

          SmartSleepThresholdKey.GYRO_HANDHELD_THRESHOLD_RAD_S -> (signalMask and MASK_GYRO) != 0L

          SmartSleepThresholdKey.DARK_LUX_THRESHOLD -> (signalMask and (MASK_DARK_LUX or MASK_BRIGHT_LUX)) != 0L

          SmartSleepThresholdKey.DARK_LUX_BOOST -> (signalMask and MASK_DARK_LUX) != 0L

          SmartSleepThresholdKey.BRIGHT_LUX_THRESHOLD,
          SmartSleepThresholdKey.BRIGHT_LUX_SLOWDOWN,
          -> (signalMask and MASK_BRIGHT_LUX) != 0L

          SmartSleepThresholdKey.CIRCADIAN_NIGHT_BOOST -> (signalMask and MASK_CORE_NIGHT) != 0L

          SmartSleepThresholdKey.DAYTIME_SLOWDOWN -> (signalMask and MASK_DAYTIME) != 0L

          SmartSleepThresholdKey.CHARGING_BOOST -> (signalMask and MASK_CHARGING) != 0L

          SmartSleepThresholdKey.DND_BOOST -> (signalMask and MASK_DND) != 0L

          SmartSleepThresholdKey.ALARM_PROXIMITY_MAX_HOURS,
          SmartSleepThresholdKey.NEXT_ALARM_BOOST,
          -> (signalMask and MASK_ALARM) != 0L

          SmartSleepThresholdKey.FACE_DOWN_BOOST -> (signalMask and MASK_FACE_DOWN) != 0L

          SmartSleepThresholdKey.QUIET_VOLUME_THRESHOLD -> (signalMask and MASK_QUIET_VOL) != 0L

          SmartSleepThresholdKey.DIM_SCREEN_THRESHOLD -> (signalMask and MASK_BRIGHTNESS) != 0L

          SmartSleepThresholdKey.QUIET_DIM_BOOST -> (signalMask and (MASK_QUIET_VOL or MASK_BRIGHTNESS)) != 0L

          SmartSleepThresholdKey.LOCK_DURATION_RAMP_MINUTES,
          SmartSleepThresholdKey.LOCK_DURATION_BOOST,
          -> (signalMask and MASK_LOCK_RAMP) != 0L

          SmartSleepThresholdKey.SPEED_THRESHOLD_KMH -> (signalMask and MASK_DRIVING) != 0L

          SmartSleepThresholdKey.CABIN_PRESSURE_THRESHOLD_HPA -> (signalMask and MASK_PRESSURE) != 0L

          SmartSleepThresholdKey.WIFI_FLIGHT_BOOST -> (signalMask and MASK_WIFI_FLIGHT) != 0L

          SmartSleepThresholdKey.CELLULAR_SLOWDOWN -> (signalMask and MASK_CELLULAR) != 0L

          SmartSleepThresholdKey.BLUETOOTH_AUDIO_BOOST -> (signalMask and MASK_BLUETOOTH_AUDIO) != 0L

          SmartSleepThresholdKey.SPEAKER_LOUD_SLOWDOWN -> (signalMask and MASK_SPEAKER_LOUD) != 0L

          else -> false
        }
    }

    companion object {
      const val MIN_SESSIONS_FOR_THRESHOLDS = 3
      const val MIN_SESSIONS_FOR_MULTIPLIERS = 5
      const val MIN_BURSTS_FOR_SHAKE_FADE = 2
      const val PREMATURE_ASYMMETRY_WEIGHT = 3.0
      const val HUBER_DELTA_MINUTES = 5.0
      const val RECENCY_DECAY = 0.96
      const val L2_PRIOR_LAMBDA = 0.15

      private const val PREMATURE_RESCUE_BASE_PENALTY = 1.0
      private const val AWAKE_RESCUE_MARGIN_MS = 3L * 60_000L
      private const val UNTRIGGERED_PENALTY_MS = 15L * 60_000L
      private const val MILLIS_PER_MINUTE = 60_000.0
      private const val MILLIS_PER_DAY = 86_400_000.0
      private const val MAX_AGE_DAYS = 365.0
      private const val STEP_WINDOW_MS = 10_000L
      private const val MAX_MERGE_DT_MS = 30_000L
      private const val MAX_PROBES_PER_DIR = 5
      private const val IMPROVEMENT_EPSILON = 1e-6
      private const val LOSS_TIE_EPSILON = 1e-12

      private const val RAW_GRAVITY_MIN_MS2 = 7.5f
      private const val RAW_GRAVITY_MAX_MS2 = 12.5f
      private const val SHAKE_BURST_MARGIN = 0.80f
      private const val SHAKE_TRUST_RADIUS_MS2 = 2.0f
      private const val TOSS_BURST_MARGIN = 0.70f
      private const val TOSS_TRUST_RADIUS_MS2 = 0.35f
      private const val HANDHELD_BURST_MARGIN = 0.85f
      private const val HANDHELD_TRUST_RADIUS_MS2 = 0.40f
      private const val GYRO_TRUST_RADIUS_RAD_S = 0.10f
      private const val CANARY_FADE_HEADROOM_SECONDS = 10f
      private const val CANARY_FADE_TRUST_RADIUS_SEC = 30
      private const val WAKE_WINDOW_START_MINUTE = 3 * 60
      private const val WAKE_WINDOW_END_MINUTE = 13 * 60
      private const val MIN_POST_EXPIRY_WAKE_DELAY_MS = 4L * 3_600_000L
      private const val MAX_POST_EXPIRY_WAKE_DELAY_MS = 18L * 3_600_000L
      private const val CIRCULAR_MEAN_EPSILON = 1e-6
      private const val MIN_VALID_PLAYBACK_SPEED = 0.1f

      private const val MASK_DARK_LUX = 1L shl 0
      private const val MASK_BRIGHT_LUX = 1L shl 19
      private const val MASK_GYRO = 1L shl 1
      private const val MASK_CHARGING = 1L shl 2
      private const val MASK_DND = 1L shl 3
      private const val MASK_ALARM = 1L shl 4
      private const val MASK_FACE_DOWN = 1L shl 5
      private const val MASK_QUIET_VOL = 1L shl 6
      private const val MASK_BRIGHTNESS = 1L shl 7
      private const val MASK_LOCK_RAMP = 1L shl 8
      private const val MASK_WIFI_FLIGHT = 1L shl 9
      private const val MASK_CELLULAR = 1L shl 10
      private const val MASK_BLUETOOTH_AUDIO = 1L shl 11
      private const val MASK_SPEAKER_LOUD = 1L shl 12
      private const val MASK_MATTRESS = 1L shl 13
      private const val MASK_HANDHELD = 1L shl 14
      private const val MASK_DRIVING = 1L shl 15
      private const val MASK_PRESSURE = 1L shl 16
      private const val MASK_CORE_NIGHT = 1L shl 17
      private const val MASK_DAYTIME = 1L shl 18
    }
  }
