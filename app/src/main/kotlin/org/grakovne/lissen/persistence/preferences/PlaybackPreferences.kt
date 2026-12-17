package org.grakovne.lissen.persistence.preferences

import com.squareup.moshi.Types
import kotlinx.coroutines.flow.Flow
import org.grakovne.lissen.common.AudioFocusLossPolicy
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.EqualizerSettings
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepThresholdKey
import org.grakovne.lissen.domain.TimerOption
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlaybackPreferences
  @Inject
  constructor(
    private val store: SecurePreferenceStore,
    private val libraryPreferences: LibraryPreferences,
  ) {
    private val playingItemLock = Any()
    private val learnedStateLock = Any()
    private val perBookTimerLock = Any()
    private val playingItems = CachedValue { readPlayingItems() }

    val hasLastPlayingItemFlow: Flow<Boolean> = store.asFlow(KEY_PLAYING_ITEM) { getLastPlayingItem() != null }
    val lastPlayingItemFlow: Flow<DetailedItem?> = store.asFlow(KEY_PLAYING_ITEM, ::getLastPlayingItem)
    val playbackVolumeBoostFlow: Flow<Int> = store.asFlow(KEY_VOLUME_BOOST, ::getPlaybackVolumeBoost)
    val audioFocusLossPolicyFlow: Flow<AudioFocusLossPolicy> = store.asFlow(KEY_AUDIO_FOCUS_LOSS_POLICY, ::getAudioFocusLossPolicy)
    val seekTimeFlow: Flow<SeekTime> = store.asFlow(KEY_PREFERRED_SEEK_TIME, ::getSeekTime)
    val equalizerFlow: Flow<EqualizerSettings> = store.asFlow(KEY_EQUALIZER, ::getEqualizer)
    val sleepTimerSettingsFlow: Flow<SleepTimerSettings> = store.asFlow(KEY_SLEEP_TIMER_SETTINGS, ::getSleepTimerSettings)
    val defaultTimerOptionFlow: Flow<TimerOption?> = store.asFlow(KEY_DEFAULT_SLEEP_TIMER, ::getDefaultTimerOption)
    val smartSleepLearnedStateFlow: Flow<SmartSleepLearnedState> =
      store.asFlow(KEY_SMART_SLEEP_LEARNED_STATE, ::getSmartSleepLearnedState)

    fun getPlaybackVolumeBoost(): Int =
      try {
        store.getInt(KEY_VOLUME_BOOST, 0)
      } catch (e: ClassCastException) {
        Timber.w("Stored volume boost has wrong type, resetting due to: ${e.message}")
        store.remove(KEY_VOLUME_BOOST)
        0
      }

    fun savePlaybackVolumeBoost(db: Int) = store.putInt(KEY_VOLUME_BOOST, db)

    fun getPlaybackSpeed(): Float = store.getFloat(KEY_PREFERRED_PLAYBACK_SPEED, 1f)

    fun savePlaybackSpeed(factor: Float) = store.putFloat(KEY_PREFERRED_PLAYBACK_SPEED, factor)

    fun getSoftwareCodecsEnabled(): Boolean = store.getBoolean(KEY_SOFTWARE_CODECS, false)

    fun saveSoftwareCodecsEnabled(value: Boolean) = store.putBoolean(KEY_SOFTWARE_CODECS, value)

    fun getAudioFocusLossPolicy(): AudioFocusLossPolicy =
      store
        .getString(KEY_AUDIO_FOCUS_LOSS_POLICY)
        ?.let { runCatching { AudioFocusLossPolicy.valueOf(it) }.getOrNull() }
        ?: AudioFocusLossPolicy.LOWER_VOLUME

    fun saveAudioFocusLossPolicy(policy: AudioFocusLossPolicy) = store.putString(KEY_AUDIO_FOCUS_LOSS_POLICY, policy.name)

    fun savePlayingItem(item: DetailedItem) {
      savePlayingItemInternal(
        libraryId = item.libraryId ?: return,
        item = item,
      )
    }

    fun clearPlayingItem(itemId: String? = null) {
      val libraryId =
        itemId?.let(::findLibraryIdByItemId)
          ?: libraryPreferences.activeLibraryId()
          ?: return

      savePlayingItemInternal(libraryId = libraryId, item = null)
    }

    private fun findLibraryIdByItemId(itemId: String): String? {
      val items = playingItems.get()
      val activeLibraryId = libraryPreferences.activeLibraryId()

      if (activeLibraryId != null && items[activeLibraryId]?.id == itemId) {
        return activeLibraryId
      }

      return items.entries.firstOrNull { it.value.id == itemId }?.key
    }

    fun getPlayingItem(): DetailedItem? {
      val libraryId = libraryPreferences.activeLibraryId() ?: return null
      return playingItems.get()[libraryId]
    }

    fun getLastPlayingItem(): DetailedItem? =
      when (val libraryId = store.getString(KEY_LAST_PLAYING_LIBRARY_ID)) {
        null -> getPlayingItem()
        else -> playingItems.get()[libraryId]
      }

    fun clearPlayingItems() {
      synchronized(playingItemLock) {
        playingItems.set(emptyMap())
        store.remove(listOf(KEY_PLAYING_ITEM, KEY_LAST_PLAYING_LIBRARY_ID))
      }
    }

    fun getSeekTime(): SeekTime {
      val json = store.getString(KEY_PREFERRED_SEEK_TIME) ?: return SeekTime.Default
      return try {
        moshi.adapter(SeekTime::class.java).fromJson(json) ?: SeekTime.Default
      } catch (e: Exception) {
        Timber.w("Stored seek time is malformed, resetting due to: ${e.message}")
        store.remove(KEY_PREFERRED_SEEK_TIME, commit = true)
        SeekTime.Default
      }
    }

    fun saveSeekTime(seekTime: SeekTime) {
      val json = moshi.adapter(SeekTime::class.java).toJson(seekTime)
      store.putString(KEY_PREFERRED_SEEK_TIME, json, commit = true)
    }

    fun getEqualizer(): EqualizerSettings {
      val json = store.getString(KEY_EQUALIZER) ?: return EqualizerSettings.Default
      return try {
        moshi.adapter(EqualizerSettings::class.java).fromJson(json) ?: EqualizerSettings.Default
      } catch (e: Exception) {
        Timber.w("Stored equalizer is malformed, resetting due to: ${e.message}")
        store.remove(KEY_EQUALIZER, commit = true)
        EqualizerSettings.Default
      }
    }

    fun saveEqualizer(settings: EqualizerSettings) {
      val json = moshi.adapter(EqualizerSettings::class.java).toJson(settings)
      store.putString(KEY_EQUALIZER, json, commit = true)
    }

    fun getDefaultTimerOption(): TimerOption? {
      val json = store.getString(KEY_DEFAULT_SLEEP_TIMER) ?: return null
      return try {
        moshi.adapter(TimerOptionDto::class.java).fromJson(json)?.toTimerOption()
      } catch (t: Throwable) {
        Timber.w("Unable to read default sleep timer due to: ${t.message}")
        null
      }
    }

    fun saveDefaultTimerOption(option: TimerOption?) {
      when (option) {
        null -> store.remove(KEY_DEFAULT_SLEEP_TIMER)
        else -> store.putString(KEY_DEFAULT_SLEEP_TIMER, moshi.adapter(TimerOptionDto::class.java).toJson(option.toDto()))
      }
    }

    fun getPerBookTimerOption(bookId: String): TimerOption? = perBookTimerOptions()[bookId]?.toTimerOption()

    fun savePerBookTimerOption(
      bookId: String,
      option: TimerOption?,
    ) = synchronized(perBookTimerLock) {
      val current = perBookTimerOptions()
      val updated = if (option == null) current - bookId else current + (bookId to option.toDto())
      store.putPerItem(KEY_BOOK_SLEEP_TIMER, updated, timerOptionDtoAdapter)
    }

    fun getEffectiveTimerOption(bookId: String?): TimerOption? = bookId?.let(::getPerBookTimerOption) ?: getDefaultTimerOption()

    private fun perBookTimerOptions(): Map<String, TimerOptionDto> = store.getPerItem(KEY_BOOK_SLEEP_TIMER, timerOptionDtoAdapter)

    fun getSleepTimerSettings(): SleepTimerSettings {
      val json = store.getString(KEY_SLEEP_TIMER_SETTINGS) ?: return SleepTimerSettings.Default
      return try {
        moshi.adapter(SleepTimerSettings::class.java).fromJson(json)?.clamped() ?: SleepTimerSettings.Default
      } catch (e: Exception) {
        Timber.w("Stored sleep timer settings are malformed, resetting due to: ${e.message}")
        store.remove(KEY_SLEEP_TIMER_SETTINGS, commit = true)
        SleepTimerSettings.Default
      }
    }

    fun saveSleepTimerSettings(settings: SleepTimerSettings) {
      val json = moshi.adapter(SleepTimerSettings::class.java).toJson(settings.clamped())
      store.putString(KEY_SLEEP_TIMER_SETTINGS, json, commit = true)
    }

    fun getSmartSleepLearnedState(): SmartSleepLearnedState =
      synchronized(learnedStateLock) {
        val json = store.getString(KEY_SMART_SLEEP_LEARNED_STATE) ?: return@synchronized SmartSleepLearnedState.Empty
        try {
          moshi.adapter(SmartSleepLearnedState::class.java).fromJson(json)?.clamped() ?: SmartSleepLearnedState.Empty
        } catch (e: Exception) {
          Timber.w("Stored smart sleep learned state is malformed, resetting due to: ${e.message}")
          store.remove(KEY_SMART_SLEEP_LEARNED_STATE, commit = true)
          SmartSleepLearnedState.Empty
        }
      }

    fun saveSmartSleepLearnedState(state: SmartSleepLearnedState) {
      synchronized(learnedStateLock) {
        val json = moshi.adapter(SmartSleepLearnedState::class.java).toJson(state.clamped())
        store.putString(KEY_SMART_SLEEP_LEARNED_STATE, json, commit = true)
      }
    }

    fun updateSmartSleepLearnedState(transform: (SmartSleepLearnedState) -> SmartSleepLearnedState): SmartSleepLearnedState =
      synchronized(learnedStateLock) {
        val updated = transform(getSmartSleepLearnedState()).clamped()
        saveSmartSleepLearnedState(updated)
        updated
      }

    fun commitOptimizedLearnedState(
      baseline: SmartSleepLearnedState,
      optimized: SmartSleepLearnedState,
      latestSettings: SleepTimerSettings = getSleepTimerSettings(),
    ): SmartSleepLearnedState =
      synchronized(learnedStateLock) {
        val cleanSettings = latestSettings.clamped()
        val latest = getSmartSleepLearnedState().clamped()
        val cleanBaseline = baseline.clamped()
        val cleanOpt = optimized.clamped()

        fun <T> mergeKnob(
          isLearnActive: Boolean,
          baseVal: T,
          latestVal: T,
          optVal: T,
        ): T = if (isLearnActive && latestVal == baseVal) optVal else latestVal

        val merged =
          latest.copy(
            scheduleStartMinutes =
              mergeKnob(
                cleanSettings.scheduleStartMinutes.learnEnabled,
                cleanBaseline.scheduleStartMinutes,
                latest.scheduleStartMinutes,
                cleanOpt.scheduleStartMinutes,
              ),
            scheduleEndMinutes =
              mergeKnob(
                cleanSettings.scheduleEndMinutes.learnEnabled,
                cleanBaseline.scheduleEndMinutes,
                latest.scheduleEndMinutes,
                cleanOpt.scheduleEndMinutes,
              ),
            nightstandBaseMinutes =
              mergeKnob(
                cleanSettings.nightstandBaseMinutes.learnEnabled,
                cleanBaseline.nightstandBaseMinutes,
                latest.nightstandBaseMinutes,
                cleanOpt.nightstandBaseMinutes,
              ),
            mattressStillnessMinutes =
              mergeKnob(
                cleanSettings.mattressStillnessMinutes.learnEnabled,
                cleanBaseline.mattressStillnessMinutes,
                latest.mattressStillnessMinutes,
                cleanOpt.mattressStillnessMinutes,
              ),
            mattressTossThresholdMs2 =
              mergeKnob(
                cleanSettings.mattressTossThresholdMs2.learnEnabled,
                cleanBaseline.mattressTossThresholdMs2,
                latest.mattressTossThresholdMs2,
                cleanOpt.mattressTossThresholdMs2,
              ),
            handheldTremorRmsMs2 =
              mergeKnob(
                cleanSettings.handheldTremorRmsMs2.learnEnabled,
                cleanBaseline.handheldTremorRmsMs2,
                latest.handheldTremorRmsMs2,
                cleanOpt.handheldTremorRmsMs2,
              ),
            gyroHandheldThresholdRadS =
              mergeKnob(
                cleanSettings.gyroHandheldThresholdRadS.learnEnabled,
                cleanBaseline.gyroHandheldThresholdRadS,
                latest.gyroHandheldThresholdRadS,
                cleanOpt.gyroHandheldThresholdRadS,
              ),
            darkLuxThreshold =
              mergeKnob(
                cleanSettings.darkLuxThreshold.learnEnabled,
                cleanBaseline.darkLuxThreshold,
                latest.darkLuxThreshold,
                cleanOpt.darkLuxThreshold,
              ),
            brightLuxThreshold =
              mergeKnob(
                cleanSettings.brightLuxThreshold.learnEnabled,
                cleanBaseline.brightLuxThreshold,
                latest.brightLuxThreshold,
                cleanOpt.brightLuxThreshold,
              ),
            canaryFadeSeconds =
              mergeKnob(
                cleanSettings.canaryFadeSeconds.learnEnabled,
                cleanBaseline.canaryFadeSeconds,
                latest.canaryFadeSeconds,
                cleanOpt.canaryFadeSeconds,
              ),
            shakeThresholdMs2 =
              mergeKnob(
                cleanSettings.shakeThresholdMs2.learnEnabled,
                cleanBaseline.shakeThresholdMs2,
                latest.shakeThresholdMs2,
                cleanOpt.shakeThresholdMs2,
              ),
            extraPreFadeRewindMinutes =
              mergeKnob(
                cleanSettings.extraPreFadeRewindMinutes.learnEnabled,
                cleanBaseline.extraPreFadeRewindMinutes,
                latest.extraPreFadeRewindMinutes,
                cleanOpt.extraPreFadeRewindMinutes,
              ),
            quietVolumeThreshold =
              mergeKnob(
                cleanSettings.quietVolumeThreshold.learnEnabled,
                cleanBaseline.quietVolumeThreshold,
                latest.quietVolumeThreshold,
                cleanOpt.quietVolumeThreshold,
              ),
            dimScreenThreshold =
              mergeKnob(
                cleanSettings.dimScreenThreshold.learnEnabled,
                cleanBaseline.dimScreenThreshold,
                latest.dimScreenThreshold,
                cleanOpt.dimScreenThreshold,
              ),
            alarmProximityMaxHours =
              mergeKnob(
                cleanSettings.alarmProximityMaxHours.learnEnabled,
                cleanBaseline.alarmProximityMaxHours,
                latest.alarmProximityMaxHours,
                cleanOpt.alarmProximityMaxHours,
              ),
            lockDurationRampMinutes =
              mergeKnob(
                cleanSettings.lockDurationRampMinutes.learnEnabled,
                cleanBaseline.lockDurationRampMinutes,
                latest.lockDurationRampMinutes,
                cleanOpt.lockDurationRampMinutes,
              ),
            speedThresholdKmh =
              mergeKnob(
                cleanSettings.speedThresholdKmh.learnEnabled,
                cleanBaseline.speedThresholdKmh,
                latest.speedThresholdKmh,
                cleanOpt.speedThresholdKmh,
              ),
            cabinPressureThresholdHpa =
              mergeKnob(
                cleanSettings.cabinPressureThresholdHpa.learnEnabled,
                cleanBaseline.cabinPressureThresholdHpa,
                latest.cabinPressureThresholdHpa,
                cleanOpt.cabinPressureThresholdHpa,
              ),
            darkLuxBoost =
              mergeKnob(
                cleanSettings.darkLuxBoost.isLearnActive,
                cleanBaseline.darkLuxBoost,
                latest.darkLuxBoost,
                cleanOpt.darkLuxBoost,
              ),
            brightLuxSlowdown =
              mergeKnob(
                cleanSettings.brightLuxSlowdown.isLearnActive,
                cleanBaseline.brightLuxSlowdown,
                latest.brightLuxSlowdown,
                cleanOpt.brightLuxSlowdown,
              ),
            circadianNightBoost =
              mergeKnob(
                cleanSettings.circadianNightBoost.isLearnActive,
                cleanBaseline.circadianNightBoost,
                latest.circadianNightBoost,
                cleanOpt.circadianNightBoost,
              ),
            daytimeSlowdown =
              mergeKnob(
                cleanSettings.daytimeSlowdown.isLearnActive,
                cleanBaseline.daytimeSlowdown,
                latest.daytimeSlowdown,
                cleanOpt.daytimeSlowdown,
              ),
            chargingBoost =
              mergeKnob(
                cleanSettings.chargingBoost.isLearnActive,
                cleanBaseline.chargingBoost,
                latest.chargingBoost,
                cleanOpt.chargingBoost,
              ),
            dndBoost =
              mergeKnob(
                cleanSettings.dndBoost.isLearnActive,
                cleanBaseline.dndBoost,
                latest.dndBoost,
                cleanOpt.dndBoost,
              ),
            nextAlarmBoost =
              mergeKnob(
                cleanSettings.nextAlarmBoost.isLearnActive,
                cleanBaseline.nextAlarmBoost,
                latest.nextAlarmBoost,
                cleanOpt.nextAlarmBoost,
              ),
            faceDownBoost =
              mergeKnob(
                cleanSettings.faceDownBoost.isLearnActive,
                cleanBaseline.faceDownBoost,
                latest.faceDownBoost,
                cleanOpt.faceDownBoost,
              ),
            quietDimBoost =
              mergeKnob(
                cleanSettings.quietDimBoost.isLearnActive,
                cleanBaseline.quietDimBoost,
                latest.quietDimBoost,
                cleanOpt.quietDimBoost,
              ),
            lockDurationBoost =
              mergeKnob(
                cleanSettings.lockDurationBoost.isLearnActive,
                cleanBaseline.lockDurationBoost,
                latest.lockDurationBoost,
                cleanOpt.lockDurationBoost,
              ),
            wifiFlightBoost =
              mergeKnob(
                cleanSettings.wifiFlightBoost.isLearnActive,
                cleanBaseline.wifiFlightBoost,
                latest.wifiFlightBoost,
                cleanOpt.wifiFlightBoost,
              ),
            cellularSlowdown =
              mergeKnob(
                cleanSettings.cellularSlowdown.isLearnActive,
                cleanBaseline.cellularSlowdown,
                latest.cellularSlowdown,
                cleanOpt.cellularSlowdown,
              ),
            bluetoothAudioBoost =
              mergeKnob(
                cleanSettings.bluetoothAudioBoost.isLearnActive,
                cleanBaseline.bluetoothAudioBoost,
                latest.bluetoothAudioBoost,
                cleanOpt.bluetoothAudioBoost,
              ),
            speakerLoudSlowdown =
              mergeKnob(
                cleanSettings.speakerLoudSlowdown.isLearnActive,
                cleanBaseline.speakerLoudSlowdown,
                latest.speakerLoudSlowdown,
                cleanOpt.speakerLoudSlowdown,
              ),
            localGroundPressureHpa =
              if (latest.localGroundPressureHpa == cleanBaseline.localGroundPressureHpa) {
                cleanOpt.localGroundPressureHpa ?: latest.localGroundPressureHpa
              } else {
                latest.localGroundPressureHpa
              },
            trainedSessionsCount = maxOf(latest.trainedSessionsCount, cleanOpt.trainedSessionsCount),
            lastOptimizedAtEpochMs = cleanOpt.lastOptimizedAtEpochMs ?: latest.lastOptimizedAtEpochMs,
            lastReplayLoss = cleanOpt.lastReplayLoss ?: latest.lastReplayLoss,
            lastUnrescuedExpiry = latest.lastUnrescuedExpiry,
          )
        val clampedMerged = merged.clamped()

        saveSmartSleepLearnedState(clampedMerged)
        clampedMerged
      }

    fun resetLearnedThreshold(key: SmartSleepThresholdKey) {
      updateSmartSleepLearnedState { it.clearKey(key) }
    }

    fun resetLearnedThresholds(keys: Iterable<SmartSleepThresholdKey>) {
      updateSmartSleepLearnedState { state -> keys.fold(state) { acc, key -> acc.clearKey(key) } }
    }

    fun resetAllLearnedThresholds() {
      synchronized(learnedStateLock) {
        store.remove(KEY_SMART_SLEEP_LEARNED_STATE, commit = true)
      }
    }

    fun wasSmartSleepPermissionsPromptedOnce(): Boolean = store.getBoolean(KEY_SMART_SLEEP_PERMISSIONS_PROMPTED, false)

    fun setSmartSleepPermissionsPromptedOnce(value: Boolean) = store.putBoolean(KEY_SMART_SLEEP_PERMISSIONS_PROMPTED, value)

    fun getRewindOnPause(): RewindOnPauseSettings {
      val json = store.getString(KEY_REWIND_ON_PAUSE) ?: return RewindOnPauseSettings.Default
      return try {
        moshi.adapter(RewindOnPauseSettings::class.java).fromJson(json)?.clamped() ?: RewindOnPauseSettings.Default
      } catch (e: Exception) {
        Timber.w("Stored rewind on pause settings are malformed, resetting due to: ${e.message}")
        store.remove(KEY_REWIND_ON_PAUSE, commit = true)
        RewindOnPauseSettings.Default
      }
    }

    fun saveRewindOnPause(settings: RewindOnPauseSettings) {
      val json = moshi.adapter(RewindOnPauseSettings::class.java).toJson(settings.clamped())
      store.putString(KEY_REWIND_ON_PAUSE, json, commit = true)
    }

    private fun savePlayingItemInternal(
      libraryId: String,
      item: DetailedItem?,
    ) {
      synchronized(playingItemLock) {
        val current = playingItems.get().toMutableMap()

        if (item == null) {
          current.remove(libraryId)
        } else {
          current[libraryId] = item
        }

        try {
          val adapter = moshi.adapter<Map<String, DetailedItem>>(playingItemsType)
          val json = adapter.toJson(current)

          item?.let { store.putString(KEY_LAST_PLAYING_LIBRARY_ID, libraryId) }
          playingItems.set(current)
          store.putString(KEY_PLAYING_ITEM, json)
        } catch (t: Throwable) {
          Timber.w("Unable to persist playing item for $libraryId due to: ${t.message}")
        }
      }
    }

    private fun readPlayingItems(): Map<String, DetailedItem> =
      try {
        store
          .getString(KEY_PLAYING_ITEM)
          ?.let { moshi.adapter<Map<String, DetailedItem>>(playingItemsType).fromJson(it) }
          ?: emptyMap()
      } catch (t: Throwable) {
        Timber.w("Unable to read stored playing items, returning empty due to: ${t.message}")
        emptyMap()
      }

    companion object {
      private const val KEY_PLAYING_ITEM = "playing_item"
      private const val KEY_LAST_PLAYING_LIBRARY_ID = "last_playing_library_id"
      private const val KEY_VOLUME_BOOST = "volume_boost"
      private const val KEY_PREFERRED_PLAYBACK_SPEED = "preferred_playback_speed"
      private const val KEY_PREFERRED_SEEK_TIME = "preferred_seek_time"
      private const val KEY_SOFTWARE_CODECS = "software_codecs"
      private const val KEY_AUDIO_FOCUS_LOSS_POLICY = "audio_focus_loss_policy"
      private const val KEY_EQUALIZER = "equalizer"
      private const val KEY_DEFAULT_SLEEP_TIMER = "default_sleep_timer"
      private const val KEY_BOOK_SLEEP_TIMER = "book_sleep_timer"
      private const val KEY_SLEEP_TIMER_SETTINGS = "sleep_timer_settings"
      private const val KEY_SMART_SLEEP_LEARNED_STATE = "smart_sleep_learned_state"
      private const val KEY_SMART_SLEEP_PERMISSIONS_PROMPTED = "smart_sleep_permissions_prompted"

      // 1.4.5 to 1.6.0 left {"enabled":…,"time":"SEEK_5"} under "rewind_on_pause", which would load as enabled
      private const val KEY_REWIND_ON_PAUSE = "rewind_on_pause_settings"

      private val timerOptionDtoAdapter = moshi.adapter(TimerOptionDto::class.java)

      private val playingItemsType =
        Types.newParameterizedType(
          Map::class.java,
          String::class.java,
          DetailedItem::class.java,
        )
    }
  }
