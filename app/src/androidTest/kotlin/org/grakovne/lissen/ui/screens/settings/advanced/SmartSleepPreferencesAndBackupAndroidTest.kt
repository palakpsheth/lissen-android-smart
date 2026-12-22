package org.grakovne.lissen.ui.screens.settings.advanced

import androidx.test.ext.junit.runners.AndroidJUnit4
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.grakovne.lissen.common.AudioFocusLossPolicy
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.common.NetworkTypeAutoCache
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.domain.AmbientSoundMode
import org.grakovne.lissen.domain.EqualizerSettings
import org.grakovne.lissen.domain.LastUnrescuedExpiry
import org.grakovne.lissen.domain.LearnableFloat
import org.grakovne.lissen.domain.LearnableInt
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.SmartSleepSurface
import org.grakovne.lissen.domain.SmartTimerOption
import org.grakovne.lissen.domain.connection.LocalUrl
import org.grakovne.lissen.domain.connection.ServerRequestHeader
import org.grakovne.lissen.persistence.preferences.AppearancePreferences
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.DiagnosticsPreferences
import org.grakovne.lissen.persistence.preferences.DownloadPreferences
import org.grakovne.lissen.persistence.preferences.LibraryPreferences
import org.grakovne.lissen.persistence.preferences.PlaybackPreferences
import org.grakovne.lissen.persistence.preferences.PreferencesReset
import org.grakovne.lissen.persistence.preferences.SecurePreferenceStore
import org.grakovne.lissen.persistence.preferences.SettingsBackup
import org.grakovne.lissen.persistence.preferences.SettingsBackupManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import javax.inject.Inject

@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class SmartSleepPreferencesAndBackupAndroidTest {
  @get:Rule
  val hiltRule = HiltAndroidRule(this)

  @Inject
  lateinit var preferencesReset: PreferencesReset

  @Inject
  lateinit var securePreferenceStore: SecurePreferenceStore

  @Inject
  lateinit var settingsBackupManager: SettingsBackupManager

  @Inject
  lateinit var appearancePreferences: AppearancePreferences

  @Inject
  lateinit var playbackPreferences: PlaybackPreferences

  @Inject
  lateinit var libraryPreferences: LibraryPreferences

  @Inject
  lateinit var downloadPreferences: DownloadPreferences

  @Inject
  lateinit var connectionPreferences: ConnectionPreferences

  @Inject
  lateinit var diagnosticsPreferences: DiagnosticsPreferences

  @Before
  fun setUp() {
    hiltRule.inject()
    securePreferenceStore.preferences
      .edit()
      .clear()
      .commit()
    preferencesReset.clearAll()
  }

  @After
  fun tearDown() {
    securePreferenceStore.preferences
      .edit()
      .clear()
      .commit()
    preferencesReset.clearAll()
  }

  @Test
  fun settingsBackup_fullOldAndNewRoundTrip_preservesAllSettingsAndStripsLastUnrescuedExpiry() {
    appearancePreferences.saveColorScheme(ColorScheme.BLACK)
    appearancePreferences.saveMaterialYouColors(true)
    playbackPreferences.savePlaybackSpeed(1.35f)
    playbackPreferences.savePlaybackVolumeBoost(6)
    playbackPreferences.saveSeekTime(SeekTime(rewind = 15, forward = 45))
    playbackPreferences.saveRewindOnPause(RewindOnPauseSettings(enabled = true, seconds = 10))
    playbackPreferences.saveEqualizer(EqualizerSettings(gains = listOf(2, -1, 0, 3, 1)))
    playbackPreferences.saveAudioFocusLossPolicy(AudioFocusLossPolicy.PAUSE)
    playbackPreferences.saveSoftwareCodecsEnabled(true)
    playbackPreferences.saveDefaultTimerOption(SmartTimerOption)

    libraryPreferences.saveHideCompleted(true)
    downloadPreferences.saveAutoDownloadNetworkType(NetworkTypeAutoCache.WIFI_OR_CELLULAR)
    downloadPreferences.saveAutoDownloadDelayed(true)
    downloadPreferences.saveDownloadChaptersCount(4)
    val customHeaders =
      listOf(
        ServerRequestHeader(name = "CF-Access-Client-Id", value = "client-id-42"),
        ServerRequestHeader(name = "X-Custom-Auth", value = "secret-token-99"),
      )
    val localUrls =
      listOf(
        LocalUrl(route = "http://192.168.1.50:13378"),
        LocalUrl(route = "https://abs.home.arpa:8443"),
      )
    connectionPreferences.saveSslBypass(true)
    connectionPreferences.saveUserAgent("LissenSmartRoundTrip/1.0")
    connectionPreferences.saveCustomHeaders(customHeaders)
    connectionPreferences.saveLocalUrls(localUrls)
    diagnosticsPreferences.saveActivityLoggingEnabled(false)

    val customSmartSettings =
      SleepTimerSettings.Default
        .copy(
          fadeEnabled = true,
          fadeSeconds = 45,
          scheduleEnabled = false,
          shakeToExtendInFade = false,
          createLastAwakeBookmark = false,
          suppressInAndroidAuto = false,
          suppressAboveSpeedEnabled = false,
          stepDetectorEnabled = false,
          ambientSoundMode = AmbientSoundMode.SOFT_RAIN,
          ambientSoundMinutes = 25,
          ambientSoundVolume = 0.30f,
          localTelemetryEnabled = false,
          rawWaveformFlightRecorderEnabled = false,
          autoReplayOptimizationEnabled = false,
          localTelemetryMaxStorageMb = 150,
          scheduleStartMinutes = LearnableInt(23 * 60 + 15, learnEnabled = false),
          scheduleEndMinutes = LearnableInt(6 * 60 + 30, learnEnabled = false),
          nightstandBaseMinutes = LearnableInt(22, learnEnabled = false),
          darkLuxThreshold = LearnableFloat(6.0f, learnEnabled = true),
          brightLuxThreshold = LearnableFloat(40.0f, learnEnabled = false),
          darkLuxBoost = LearnableFloat(1.45f, learnEnabled = false),
        ).clamped()
    val customLearned =
      SmartSleepLearnedState(
        scheduleStartMinutes = 22 * 60 + 45,
        nightstandBaseMinutes = 26,
        darkLuxBoost = 1.35f,
        localGroundPressureHpa = 835.0f,
        trainedSessionsCount = 8,
        lastOptimizedAtEpochMs = 1765584000000L,
        lastReplayLoss = 39.5f,
        lastUnrescuedExpiry =
          LastUnrescuedExpiry(
            bookId = "book-1",
            expiryEpochMs = 1765584100000L,
            rewoundToBookSeconds = 420.0,
            appliedExtraRewindMinutes = 3,
            surface = SmartSleepSurface.MATTRESS,
          ),
      )
    playbackPreferences.saveSleepTimerSettings(customSmartSettings)
    playbackPreferences.saveSmartSleepLearnedState(customLearned)

    // Real Moshi JSON export -> FULL wipe of secure_prefs -> verify defaults -> real Moshi JSON import
    val adapter = moshi.adapter(SettingsBackup::class.java)
    val json = adapter.toJson(settingsBackupManager.exportSettings())
    val decoded = adapter.fromJson(json)
    assertNotNull("SettingsBackup JSON round-trip returned null", decoded)

    securePreferenceStore.preferences
      .edit()
      .clear()
      .commit()
    preferencesReset.clearAll()
    assertEquals(ColorScheme.FOLLOW_SYSTEM, appearancePreferences.getColorScheme())
    assertEquals(false, appearancePreferences.getMaterialYouColors())
    assertEquals(NetworkTypeAutoCache.WIFI_ONLY, downloadPreferences.getAutoDownloadNetworkType())
    assertEquals(true, diagnosticsPreferences.isActivityLoggingEnabled())
    assertEquals(emptyList<ServerRequestHeader>(), connectionPreferences.getCustomHeaders())
    assertEquals(emptyList<LocalUrl>(), connectionPreferences.getLocalUrls())
    assertEquals(SleepTimerSettings.Default, playbackPreferences.getSleepTimerSettings())
    assertEquals(SmartSleepLearnedState.Empty, playbackPreferences.getSmartSleepLearnedState())

    settingsBackupManager.importSettings(decoded!!)

    // Stock settings preserved
    assertEquals(ColorScheme.BLACK, appearancePreferences.getColorScheme())
    assertEquals(true, appearancePreferences.getMaterialYouColors())
    assertEquals(1.35f, playbackPreferences.getPlaybackSpeed(), 0.001f)
    assertEquals(6, playbackPreferences.getPlaybackVolumeBoost())
    assertEquals(SeekTime(rewind = 15, forward = 45), playbackPreferences.getSeekTime())
    assertEquals(RewindOnPauseSettings(enabled = true, seconds = 10), playbackPreferences.getRewindOnPause())
    assertEquals(EqualizerSettings(gains = listOf(2, -1, 0, 3, 1)), playbackPreferences.getEqualizer())
    assertEquals(AudioFocusLossPolicy.PAUSE, playbackPreferences.getAudioFocusLossPolicy())
    assertEquals(true, playbackPreferences.getSoftwareCodecsEnabled())
    assertEquals(SmartTimerOption, playbackPreferences.getDefaultTimerOption())
    assertEquals(true, libraryPreferences.getHideCompleted())
    assertEquals(NetworkTypeAutoCache.WIFI_OR_CELLULAR, downloadPreferences.getAutoDownloadNetworkType())
    assertEquals(true, downloadPreferences.getAutoDownloadDelayed())
    assertEquals(4, downloadPreferences.getDownloadChaptersCount())
    assertEquals(true, connectionPreferences.getSslBypass())
    assertEquals("LissenSmartRoundTrip/1.0", connectionPreferences.getUserAgent())
    assertEquals(customHeaders, connectionPreferences.getCustomHeaders())
    assertEquals(localUrls, connectionPreferences.getLocalUrls())
    assertEquals(false, diagnosticsPreferences.isActivityLoggingEnabled())

    // Smart Sleep settings & learned state preserved; ephemeral lastUnrescuedExpiry stripped
    assertEquals(customSmartSettings, playbackPreferences.getSleepTimerSettings())
    val restoredLearned = playbackPreferences.getSmartSleepLearnedState()
    assertEquals(customLearned.copy(lastUnrescuedExpiry = null), restoredLearned)
    assertEquals(835.0f, restoredLearned.localGroundPressureHpa!!, 0.01f)
    assertNull("Ephemeral lastUnrescuedExpiry must not be restored from backup", restoredLearned.lastUnrescuedExpiry)
  }

  @Test
  fun settingsBackup_legacyStockJsonWithoutSmartSleepFields_importsCleanlyWithDefaults() {
    val legacyJson =
      """
      {
        "colorScheme": "DARK",
        "playbackSpeed": 1.25,
        "hideCompleted": true
      }
      """.trimIndent()
    val decoded = moshi.adapter(SettingsBackup::class.java).fromJson(legacyJson)
    assertNotNull(decoded)

    settingsBackupManager.importSettings(decoded!!)

    assertEquals(ColorScheme.DARK, appearancePreferences.getColorScheme())
    assertEquals(1.25f, playbackPreferences.getPlaybackSpeed(), 0.001f)
    assertEquals(true, libraryPreferences.getHideCompleted())
    assertEquals(SleepTimerSettings.Default, playbackPreferences.getSleepTimerSettings())
    assertEquals(SmartSleepLearnedState.Empty, playbackPreferences.getSmartSleepLearnedState())
  }

  @Test
  fun coupledDarkBrightLux_respectsLockedBrightThresholdInLivePreferences() {
    val lockedBrightUnclamped =
      SleepTimerSettings.Default.copy(
        darkLuxThreshold = LearnableFloat(15.0f, learnEnabled = true),
        brightLuxThreshold = LearnableFloat(25.0f, learnEnabled = false),
      )
    playbackPreferences.saveSleepTimerSettings(lockedBrightUnclamped)

    val persisted = playbackPreferences.getSleepTimerSettings()
    assertEquals(25.0f, persisted.brightLuxThreshold.manualValue, 0.01f)
    assertTrue(
      "Dark lux must clamp to <= bright/2.5 (10.0) when bright is locked, got ${persisted.darkLuxThreshold.manualValue}",
      persisted.darkLuxThreshold.manualValue <= 10.01f,
    )

    val bothManualUnclamped =
      SleepTimerSettings.Default.copy(
        darkLuxThreshold = LearnableFloat(20.0f, learnEnabled = false),
        brightLuxThreshold = LearnableFloat(30.0f, learnEnabled = false),
      )
    playbackPreferences.saveSleepTimerSettings(bothManualUnclamped)

    val persistedBothManual = playbackPreferences.getSleepTimerSettings()
    assertEquals(20.0f, persistedBothManual.darkLuxThreshold.manualValue, 0.01f)
    assertEquals(50.0f, persistedBothManual.brightLuxThreshold.manualValue, 0.01f)
  }
}
