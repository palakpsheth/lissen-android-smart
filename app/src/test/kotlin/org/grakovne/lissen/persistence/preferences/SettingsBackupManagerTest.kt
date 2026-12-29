package org.grakovne.lissen.persistence.preferences

import android.content.Context
import android.content.SharedPreferences
import com.squareup.moshi.Types
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.grakovne.lissen.channel.common.DEFAULT_USER_AGENT
import org.grakovne.lissen.common.AudioFocusLossPolicy
import org.grakovne.lissen.common.ColorScheme
import org.grakovne.lissen.common.LibraryGrouping
import org.grakovne.lissen.common.LibraryOrderingConfiguration
import org.grakovne.lissen.common.LibraryOrderingDirection
import org.grakovne.lissen.common.LibraryOrderingOption
import org.grakovne.lissen.common.NetworkTypeAutoCache
import org.grakovne.lissen.common.moshi
import org.grakovne.lissen.domain.AllItemsDownloadOption
import org.grakovne.lissen.domain.EqualizerSettings
import org.grakovne.lissen.domain.LastUnrescuedExpiry
import org.grakovne.lissen.domain.LibraryType
import org.grakovne.lissen.domain.LibraryViewSettings
import org.grakovne.lissen.domain.LibraryViewType
import org.grakovne.lissen.domain.ResetChimeSound
import org.grakovne.lissen.domain.RewindOnPauseSettings
import org.grakovne.lissen.domain.SeekTime
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.grakovne.lissen.domain.connection.LocalUrl
import org.grakovne.lissen.domain.connection.ServerRequestHeader
import org.grakovne.lissen.domain.makeId
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class SettingsBackupManagerTest {
  private val editor = mockk<SharedPreferences.Editor>(relaxed = true)
  private val sharedPreferences = mockk<SharedPreferences>(relaxed = true)
  private val context = mockk<Context>(relaxed = true)
  private lateinit var preferences: SettingsBackupManager

  @BeforeEach
  fun setup() {
    every { context.getSharedPreferences(any(), any()) } returns sharedPreferences
    every { sharedPreferences.edit() } returns editor

    every { sharedPreferences.getString(any(), any()) } answers { secondArg() }
    every { sharedPreferences.getBoolean(any(), any()) } answers { secondArg() }
    every { sharedPreferences.getInt(any(), any()) } answers { secondArg() }
    every { sharedPreferences.getFloat(any(), any()) } answers { secondArg() }

    val store = SecurePreferenceStore(context)
    val library = LibraryPreferences(store)
    preferences =
      SettingsBackupManager(
        appearance = AppearancePreferences(store),
        playback = PlaybackPreferences(store, library),
        library = library,
        download = DownloadPreferences(store),
        connection = ConnectionPreferences(store),
        diagnostics = DiagnosticsPreferences(store),
      )
  }

  @Test
  fun `exports view settings and restores them without changing older backups`() {
    val settings = LibraryViewSettings(LibraryViewType.GRID)
    val json = moshi.adapter(LibraryViewSettings::class.java).toJson(settings)
    every { sharedPreferences.getString("library_view_settings", any()) } returns json

    assertEquals(settings, preferences.exportSettings().libraryViewSettings)
    preferences.importSettings(SettingsBackup())
    verify(exactly = 0) { editor.putString("library_view_settings", any()) }

    preferences.importSettings(SettingsBackup(libraryViewSettings = settings))
    verify { editor.putString("library_view_settings", json) }
  }

  @Nested
  inner class ExportSettings {
    @Test
    fun `maps color scheme, material you, playback speed and volume boost`() {
      every { sharedPreferences.getString("preferred_color_scheme", any()) } returns "DARK"
      every { sharedPreferences.getBoolean("material_you_enabled", false) } returns true
      every { sharedPreferences.getFloat("preferred_playback_speed", 1f) } returns 1.5f
      every { sharedPreferences.getInt("volume_boost", 0) } returns 8

      val backup = preferences.exportSettings()

      assertEquals("DARK", backup.colorScheme)
      assertTrue(backup.materialYouEnabled == true)
      assertEquals(1.5f, backup.playbackSpeed)
      assertEquals(8, backup.volumeBoost)
    }

    @Test
    fun `maps seek time from stored json`() {
      every { sharedPreferences.getString("preferred_seek_time", null) } returns
        """{"rewind":15,"forward":45}"""

      val backup = preferences.exportSettings()

      assertEquals(SeekTime(rewind = 15, forward = 45), backup.seekTime)
    }

    @Test
    fun `maps equalizer from stored json`() {
      every { sharedPreferences.getString("equalizer", null) } returns
        """{"gains":[1,-2,0,3,6]}"""

      val backup = preferences.exportSettings()

      assertEquals(EqualizerSettings(gains = listOf(1, -2, 0, 3, 6)), backup.equalizer)
    }

    @Test
    fun `maps audio focus policy, software codecs, hide completed and library grouping`() {
      every { sharedPreferences.getString("audio_focus_loss_policy", any()) } returns "PAUSE"
      every { sharedPreferences.getBoolean("software_codecs", false) } returns true
      every { sharedPreferences.getBoolean("hide_completed", false) } returns true
      every { sharedPreferences.getString("library_grouping", any()) } returns "AUTHOR"

      val backup = preferences.exportSettings()

      assertEquals("PAUSE", backup.audioFocusLossPolicy)
      assertTrue(backup.softwareCodecsEnabled == true)
      assertTrue(backup.hideCompleted == true)
      assertEquals("AUTHOR", backup.libraryGrouping)
    }

    @Test
    fun `maps the grouping of every library and names the active library's one`() {
      every { sharedPreferences.getString("preferred_library_id", any()) } returns "l2"
      every { sharedPreferences.getString("library_groupings", any()) } returns """{"l1":"SERIES","l2":"PLAYLIST"}"""

      val backup = preferences.exportSettings()

      assertEquals(mapOf("l1" to "SERIES", "l2" to "PLAYLIST"), backup.libraryGroupings)
      assertEquals("PLAYLIST", backup.libraryGrouping)
    }

    @Test
    fun `maps auto download option id via DownloadOption encoding`() {
      every { sharedPreferences.getString("preferred_auto_download", null) } returns "current_item"

      val backup = preferences.exportSettings()

      assertEquals("current_item", backup.autoDownloadOptionId)
    }

    @Test
    fun `maps auto download network type, delay and chapters count`() {
      every { sharedPreferences.getString("preferred_auto_download_network_type", any()) } returns "WIFI_OR_CELLULAR"
      every { sharedPreferences.getBoolean("auto_download_delayed", false) } returns true
      every { sharedPreferences.getInt("download_chapters_count", 5) } returns 10

      val backup = preferences.exportSettings()

      assertEquals("WIFI_OR_CELLULAR", backup.autoDownloadNetworkType)
      assertTrue(backup.autoDownloadDelayed == true)
      assertEquals(10, backup.downloadChaptersCount)
    }

    @Test
    fun `maps auto download library types list`() {
      every { sharedPreferences.getString("preferred_auto_download_library_type", null) } returns
        """["LIBRARY","PODCAST"]"""

      val backup = preferences.exportSettings()

      assertEquals(listOf("LIBRARY", "PODCAST"), backup.autoDownloadLibraryTypes)
    }

    @Test
    fun `maps library ordering configuration`() {
      val configuration =
        LibraryOrderingConfiguration(
          option = LibraryOrderingOption.AUTHOR,
          direction = LibraryOrderingDirection.DESCENDING,
        )
      every { sharedPreferences.getString("preferred_library_ordering", null) } returns
        moshi.adapter(LibraryOrderingConfiguration::class.java).toJson(configuration)

      val backup = preferences.exportSettings()

      assertEquals(configuration, backup.libraryOrdering)
    }

    @Test
    fun `maps legacy default sleep timer episode option as one chapter`() {
      every { sharedPreferences.getString("default_sleep_timer", null) } returns """{"type":"episode"}"""

      val backup = preferences.exportSettings()

      assertEquals("chapters", backup.defaultSleepTimerType)
      assertNull(backup.defaultSleepTimerMinutes)
      assertEquals(1, backup.defaultSleepTimerCount)
    }

    @Test
    fun `maps default sleep timer chapters option`() {
      every { sharedPreferences.getString("default_sleep_timer", null) } returns """{"type":"chapters","count":3}"""

      val backup = preferences.exportSettings()

      assertEquals("chapters", backup.defaultSleepTimerType)
      assertNull(backup.defaultSleepTimerMinutes)
      assertEquals(3, backup.defaultSleepTimerCount)
    }

    @Test
    fun `maps default sleep timer duration option`() {
      every { sharedPreferences.getString("default_sleep_timer", null) } returns
        """{"type":"duration","minutes":20}"""

      val backup = preferences.exportSettings()

      assertEquals("duration", backup.defaultSleepTimerType)
      assertEquals(20, backup.defaultSleepTimerMinutes)
    }

    @Test
    fun `maps default sleep timer smart option`() {
      every { sharedPreferences.getString("default_sleep_timer", null) } returns
        """{"type":"smart"}"""

      val backup = preferences.exportSettings()

      assertEquals("smart", backup.defaultSleepTimerType)
      assertNull(backup.defaultSleepTimerMinutes)
    }

    @Test
    fun `maps smart sleep learned state when stored and omits when empty`() {
      assertNull(preferences.exportSettings().smartSleepLearnedState)

      val learned = SmartSleepLearnedState(nightstandBaseMinutes = 28, trainedSessionsCount = 4)
      every { sharedPreferences.getString("smart_sleep_learned_state", null) } returns
        moshi.adapter(SmartSleepLearnedState::class.java).toJson(learned)

      val backup = preferences.exportSettings()

      assertEquals(learned, backup.smartSleepLearnedState)
    }

    @Test
    fun `strips lastUnrescuedExpiry when exporting smart sleep learned state`() {
      val expiry =
        LastUnrescuedExpiry(
          bookId = "book-local-only",
          expiryEpochMs = 1_750_000_000_000L,
          rewoundToBookSeconds = 420.0,
          appliedExtraRewindMinutes = 2,
        )
      val learnedWithExpiry =
        SmartSleepLearnedState(
          nightstandBaseMinutes = 28,
          trainedSessionsCount = 4,
          lastUnrescuedExpiry = expiry,
        )
      every { sharedPreferences.getString("smart_sleep_learned_state", null) } returns
        moshi.adapter(SmartSleepLearnedState::class.java).toJson(learnedWithExpiry)

      val backup = preferences.exportSettings()
      assertEquals(SmartSleepLearnedState(nightstandBaseMinutes = 28, trainedSessionsCount = 4), backup.smartSleepLearnedState)
      assertNull(backup.smartSleepLearnedState?.lastUnrescuedExpiry)

      // When only lastUnrescuedExpiry is populated, stripping leaves Empty so backup omits it
      every { sharedPreferences.getString("smart_sleep_learned_state", null) } returns
        moshi.adapter(SmartSleepLearnedState::class.java).toJson(SmartSleepLearnedState(lastUnrescuedExpiry = expiry))
      assertNull(preferences.exportSettings().smartSleepLearnedState)
    }

    @Test
    fun `maps null default sleep timer when nothing stored`() {
      every { sharedPreferences.getString("default_sleep_timer", null) } returns null

      val backup = preferences.exportSettings()

      assertNull(backup.defaultSleepTimerType)
      assertNull(backup.defaultSleepTimerMinutes)
    }

    @Test
    fun `maps rewind on pause settings`() {
      every { sharedPreferences.getString("rewind_on_pause_settings", null) } returns
        """{"enabled":true,"seconds":10}"""

      val backup = preferences.exportSettings()

      assertEquals(RewindOnPauseSettings(enabled = true, seconds = 10), backup.rewindOnPause)
    }

    @Test
    fun `maps sleep timer settings`() {
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        """{"fadeEnabled":true,"fadeSeconds":45}"""

      val backup = preferences.exportSettings()

      assertEquals(SleepTimerSettings(fadeEnabled = true, fadeSeconds = 45), backup.sleepTimerSettings)
    }

    @Test
    fun `maps sleep timer settings defaults when nothing stored`() {
      val backup = preferences.exportSettings()

      assertEquals(SleepTimerSettings.Default, backup.sleepTimerSettings)
    }

    @Test
    fun `maps crash reporting, activity logging, force cache, bypass ssl and user agent`() {
      every { sharedPreferences.getBoolean("acra.enable", false) } returns true
      every { sharedPreferences.getBoolean("activity_logging_enabled", true) } returns false
      every { sharedPreferences.getBoolean("cache_force_enabled", false) } returns true
      every { sharedPreferences.getBoolean("bypass_ssl", false) } returns true
      every { sharedPreferences.getString("user_agent", any()) } returns "CustomAgent/2.0"

      val backup = preferences.exportSettings()

      assertTrue(backup.crashReportingEnabled == true)
      assertFalse(backup.activityLoggingEnabled == true)
      assertTrue(backup.forceCacheEnabled == true)
      assertTrue(backup.bypassSsl == true)
      assertEquals("CustomAgent/2.0", backup.userAgent)
    }

    @Test
    fun `maps custom headers and local urls`() {
      val headers = listOf(ServerRequestHeader(name = "X-Token", value = "abc"))
      val urls = listOf(LocalUrl(route = "http://192.168.1.1"))

      val headersType = Types.newParameterizedType(List::class.java, ServerRequestHeader::class.java)
      val urlsType = Types.newParameterizedType(List::class.java, LocalUrl::class.java)

      every { sharedPreferences.getString("custom_headers", null) } returns
        moshi.adapter<List<ServerRequestHeader>>(headersType).toJson(headers)
      every { sharedPreferences.getString("local_urls", null) } returns
        moshi.adapter<List<LocalUrl>>(urlsType).toJson(urls)

      val backup = preferences.exportSettings()

      assertEquals(headers, backup.customHeaders)
      assertEquals(urls, backup.localUrls)
    }

    @Test
    fun `falls back to documented defaults when nothing is stored`() {
      val backup = preferences.exportSettings()

      assertEquals(ColorScheme.FOLLOW_SYSTEM.name, backup.colorScheme)
      assertEquals(AudioFocusLossPolicy.LOWER_VOLUME.name, backup.audioFocusLossPolicy)
      assertEquals(LibraryGrouping.NONE.name, backup.libraryGrouping)
      assertEquals(NetworkTypeAutoCache.WIFI_ONLY.name, backup.autoDownloadNetworkType)
      assertEquals("disabled", backup.autoDownloadOptionId)
      assertEquals(listOf(LibraryType.LIBRARY.name, LibraryType.PODCAST.name), backup.autoDownloadLibraryTypes)
      assertEquals(SeekTime.Default, backup.seekTime)
      assertEquals(RewindOnPauseSettings.Default, backup.rewindOnPause)
      assertEquals(EqualizerSettings.Default, backup.equalizer)
      assertEquals(LibraryOrderingConfiguration.default, backup.libraryOrdering)
      assertEquals(DEFAULT_USER_AGENT, backup.userAgent)
      assertEquals(emptyList<ServerRequestHeader>(), backup.customHeaders)
      assertEquals(emptyList<LocalUrl>(), backup.localUrls)
      assertNull(backup.defaultSleepTimerType)
      assertNull(backup.defaultSleepTimerMinutes)
    }
  }

  @Nested
  inner class ImportSettings {
    @Test
    fun `saves color scheme when valid`() {
      preferences.importSettings(SettingsBackup(colorScheme = "DARK"))
      verify { editor.putString("preferred_color_scheme", "DARK") }
    }

    @Test
    fun `ignores invalid color scheme string`() {
      preferences.importSettings(SettingsBackup(colorScheme = "NOT_A_SCHEME"))
      verify(exactly = 0) { editor.putString("preferred_color_scheme", any()) }
    }

    @Test
    fun `skips color scheme when absent`() {
      preferences.importSettings(SettingsBackup(colorScheme = null))
      verify(exactly = 0) { editor.putString("preferred_color_scheme", any()) }
    }

    @Test
    fun `ignores invalid audio focus policy string`() {
      preferences.importSettings(SettingsBackup(audioFocusLossPolicy = "NOT_A_POLICY"))
      verify(exactly = 0) { editor.putString("audio_focus_loss_policy", any()) }
    }

    @Test
    fun `ignores invalid library grouping string`() {
      preferences.importSettings(SettingsBackup(libraryGrouping = "NOT_A_GROUPING"))
      verify(exactly = 0) { editor.putString("library_grouping", any()) }
      verify(exactly = 0) { editor.putString("library_groupings", any()) }
    }

    @Test
    fun `restores the grouping of every library`() {
      preferences.importSettings(SettingsBackup(libraryGroupings = mapOf("l1" to "SERIES", "l2" to "PLAYLIST", "l3" to "NOT_A_GROUPING")))

      verify { editor.putString("library_groupings", """{"l1":"SERIES","l2":"PLAYLIST"}""") }
    }

    @Test
    fun `the single grouping fills in the active library when the restored map has no entry for it`() {
      every { sharedPreferences.getString("preferred_library_id", any()) } returns "l1"

      preferences.importSettings(SettingsBackup(libraryGrouping = "SERIES", libraryGroupings = mapOf("l2" to "PLAYLIST")))

      verify { editor.putString("library_groupings", """{"l2":"PLAYLIST"}""") }
      verify { editor.putString("library_groupings", """{"l1":"SERIES"}""") }
    }

    @Test
    fun `the single grouping does not override the active library's own restored entry`() {
      every { sharedPreferences.getString("preferred_library_id", any()) } returns "l1"

      preferences.importSettings(SettingsBackup(libraryGrouping = "SERIES", libraryGroupings = mapOf("l1" to "AUTHOR")))

      verify(exactly = 1) { editor.putString("library_groupings", any()) }
      verify { editor.putString("library_groupings", """{"l1":"AUTHOR"}""") }
    }

    @Test
    fun `an old backup's single grouping applies to the active library`() {
      every { sharedPreferences.getString("preferred_library_id", any()) } returns "l1"

      preferences.importSettings(SettingsBackup(libraryGrouping = "AUTHOR"))

      verify { editor.putString("library_groupings", """{"l1":"AUTHOR"}""") }
    }

    @Test
    fun `ignores invalid auto download network type string`() {
      preferences.importSettings(SettingsBackup(autoDownloadNetworkType = "NOT_A_TYPE"))
      verify(exactly = 0) { editor.putString("preferred_auto_download_network_type", any()) }
    }

    @Test
    fun `saves scalar preferences when present`() {
      preferences.importSettings(
        SettingsBackup(
          materialYouEnabled = true,
          playbackSpeed = 1.75f,
          volumeBoost = 5,
          softwareCodecsEnabled = true,
          hideCompleted = true,
          autoDownloadDelayed = true,
          downloadChaptersCount = 12,
          crashReportingEnabled = false,
          activityLoggingEnabled = false,
          bypassSsl = true,
          userAgent = "CustomAgent/2.0",
        ),
      )

      verify { editor.putBoolean("material_you_enabled", true) }
      verify { editor.putFloat("preferred_playback_speed", 1.75f) }
      verify { editor.putInt("volume_boost", 5) }
      verify { editor.putBoolean("software_codecs", true) }
      verify { editor.putBoolean("hide_completed", true) }
      verify { editor.putBoolean("auto_download_delayed", true) }
      verify { editor.putInt("download_chapters_count", 12) }
      verify { editor.putBoolean("acra.enable", false) }
      verify { editor.putBoolean("activity_logging_enabled", false) }
      verify { editor.putBoolean("bypass_ssl", true) }
      verify { editor.putString("user_agent", "CustomAgent/2.0") }
    }

    @Test
    fun `saves seek time when present`() {
      preferences.importSettings(SettingsBackup(seekTime = SeekTime(rewind = 5, forward = 90)))

      verify {
        editor.putString(
          "preferred_seek_time",
          match { it.contains("\"rewind\":5") && it.contains("\"forward\":90") },
        )
      }
    }

    @Test
    fun `saves equalizer when present`() {
      preferences.importSettings(
        SettingsBackup(equalizer = EqualizerSettings(gains = listOf(2, 0, -3))),
      )

      verify {
        editor.putString(
          "equalizer",
          match { it.contains("[2,0,-3]") },
        )
      }
    }

    @Test
    fun `skips equalizer when absent`() {
      preferences.importSettings(SettingsBackup(equalizer = null))
      verify(exactly = 0) { editor.putString("equalizer", any()) }
    }

    @Test
    fun `saves library ordering when present`() {
      val configuration = LibraryOrderingConfiguration(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING)

      preferences.importSettings(SettingsBackup(libraryOrdering = configuration))

      verify {
        editor.putString(
          "preferred_library_ordering",
          match { it.contains("CREATED_AT") && it.contains("DESCENDING") },
        )
      }
    }

    @Test
    fun `round-trips per-grouping libraryOrderings and resets stale AUTHOR or SERIES overrides on legacy backup import`() {
      val fakePrefs = FakeSharedPreferences()
      val fakeContext = mockk<Context> { every { getSharedPreferences(any(), any()) } returns fakePrefs }
      val fakeStore = SecurePreferenceStore(fakeContext)
      val realLibrary = LibraryPreferences(fakeStore)
      val realManager =
        SettingsBackupManager(
          appearance = AppearancePreferences(fakeStore),
          playback = PlaybackPreferences(fakeStore, realLibrary),
          library = realLibrary,
          download = DownloadPreferences(fakeStore),
          connection = ConnectionPreferences(fakeStore),
          diagnostics = DiagnosticsPreferences(fakeStore),
        )

      val noneOrder = LibraryOrderingConfiguration(LibraryOrderingOption.CREATED_AT, LibraryOrderingDirection.DESCENDING)
      val authorOrder = LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.DESCENDING)
      val seriesOrder = LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.DESCENDING)

      realLibrary.saveLibraryOrdering(LibraryGrouping.NONE, noneOrder)
      realLibrary.saveLibraryOrdering(LibraryGrouping.AUTHOR, authorOrder)
      realLibrary.saveLibraryOrdering(LibraryGrouping.SERIES, seriesOrder)

      val adapter = moshi.adapter(SettingsBackup::class.java)
      val exportedJson = adapter.toJson(realManager.exportSettings())

      // Mutate local state, then restore from exported JSON
      realLibrary.saveLibraryOrderings(emptyMap())
      realManager.importSettings(adapter.fromJson(exportedJson)!!)

      assertEquals(noneOrder, realLibrary.getLibraryOrdering(LibraryGrouping.NONE))
      assertEquals(authorOrder, realLibrary.getLibraryOrdering(LibraryGrouping.AUTHOR))
      assertEquals(seriesOrder, realLibrary.getLibraryOrdering(LibraryGrouping.SERIES))

      // Importing a legacy backup (libraryOrderings == null, libraryOrdering != null) resets AUTHOR & SERIES overrides to defaults
      val legacyNone = LibraryOrderingConfiguration(LibraryOrderingOption.AUTHOR, LibraryOrderingDirection.ASCENDING)
      realManager.importSettings(SettingsBackup(libraryOrdering = legacyNone, libraryOrderings = null))

      assertEquals(legacyNone, realLibrary.getLibraryOrdering(LibraryGrouping.NONE))
      assertEquals(
        LibraryOrderingConfiguration(LibraryOrderingOption.PUBLISHED_YEAR, LibraryOrderingDirection.ASCENDING),
        realLibrary.getLibraryOrdering(LibraryGrouping.AUTHOR),
      )
      assertEquals(
        LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.ASCENDING),
        realLibrary.getLibraryOrdering(LibraryGrouping.SERIES),
      )
    }

    @Test
    fun `ignores null values and unknown grouping keys in libraryOrderings json without failing import`() {
      val fakePrefs = FakeSharedPreferences()
      val fakeContext = mockk<Context> { every { getSharedPreferences(any(), any()) } returns fakePrefs }
      val fakeStore = SecurePreferenceStore(fakeContext)
      val realLibrary = LibraryPreferences(fakeStore)
      val realManager =
        SettingsBackupManager(
          appearance = AppearancePreferences(fakeStore),
          playback = PlaybackPreferences(fakeStore, realLibrary),
          library = realLibrary,
          download = DownloadPreferences(fakeStore),
          connection = ConnectionPreferences(fakeStore),
          diagnostics = ConnectionPreferences(fakeStore).let { DiagnosticsPreferences(fakeStore) },
        )

      realLibrary.saveLibraryOrdering(
        LibraryGrouping.NONE,
        LibraryOrderingConfiguration(LibraryOrderingOption.UPDATED_AT, LibraryOrderingDirection.DESCENDING),
      )

      val rawJson =
        """
        {
          "schemaVersion": 1,
          "libraryOrderings": {
            "AUTHOR": {"option": "SERIES", "direction": "DESCENDING"},
            "SERIES": null,
            "FUTURE_GROUPING": {"option": "TITLE", "direction": "ASCENDING"}
          }
        }
        """.trimIndent()
      val parsed = moshi.adapter(SettingsBackup::class.java).fromJson(rawJson)!!
      realManager.importSettings(parsed)

      assertEquals(
        LibraryOrderingConfiguration(LibraryOrderingOption.SERIES, LibraryOrderingDirection.DESCENDING),
        realLibrary.getLibraryOrdering(LibraryGrouping.AUTHOR),
      )
      assertEquals(
        LibraryOrderingConfiguration(LibraryOrderingOption.TITLE, LibraryOrderingDirection.ASCENDING),
        realLibrary.getLibraryOrdering(LibraryGrouping.NONE),
      )
      assertNull(fakeStore.getString("preferred_library_ordering"))
    }

    @Test
    fun `maps auto download option id all_items to AllItemsDownloadOption`() {
      preferences.importSettings(SettingsBackup(autoDownloadOptionId = "all_items"))
      verify { editor.putString("preferred_auto_download", AllItemsDownloadOption.makeId()) }
    }

    @Test
    fun `maps auto download option id disabled to null option`() {
      preferences.importSettings(SettingsBackup(autoDownloadOptionId = "disabled"))
      verify { editor.remove("preferred_auto_download") }
    }

    @Test
    fun `skips auto download option id when absent`() {
      preferences.importSettings(SettingsBackup(autoDownloadOptionId = null))
      verify(exactly = 0) { editor.putString("preferred_auto_download", any()) }
    }

    @Test
    fun `filters invalid auto download library types`() {
      preferences.importSettings(SettingsBackup(autoDownloadLibraryTypes = listOf("LIBRARY", "NOT_A_TYPE")))

      verify {
        editor.putString(
          "preferred_auto_download_library_type",
          match { it.contains("LIBRARY") && !it.contains("NOT_A_TYPE") },
        )
      }
    }

    @Test
    fun `saves legacy default sleep timer episode option as one chapter`() {
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "episode"))

      verify {
        editor.putString(
          "default_sleep_timer",
          match { it.contains("\"type\":\"chapters\"") && it.contains("\"count\":1") },
        )
      }
    }

    @Test
    fun `saves default sleep timer chapters option with count`() {
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "chapters", defaultSleepTimerCount = 3))

      verify {
        editor.putString(
          "default_sleep_timer",
          match { it.contains("\"type\":\"chapters\"") && it.contains("\"count\":3") },
        )
      }
    }

    @Test
    fun `clamps imported default sleep timer chapter count to maximum`() {
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "chapters", defaultSleepTimerCount = 50_000))

      verify {
        editor.putString(
          "default_sleep_timer",
          match { it.contains("\"type\":\"chapters\"") && it.contains("\"count\":1000") },
        )
      }
    }

    @Test
    fun `ignores non-positive default sleep timer chapter count`() {
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "chapters", defaultSleepTimerCount = 0))
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "chapters", defaultSleepTimerCount = -2))

      verify(exactly = 0) { editor.putString("default_sleep_timer", any()) }
      verify(exactly = 0) { editor.remove("default_sleep_timer") }
    }

    @Test
    fun `round-trips default sleep timer chapters fields through raw Moshi JSON`() {
      val adapter = moshi.adapter(SettingsBackup::class.java)
      val rawJson = """{"defaultSleepTimerType":"chapters","defaultSleepTimerCount":4}"""
      val decoded = requireNotNull(adapter.fromJson(rawJson))

      assertEquals("chapters", decoded.defaultSleepTimerType)
      assertEquals(4, decoded.defaultSleepTimerCount)

      preferences.importSettings(decoded)
      verify {
        editor.putString(
          "default_sleep_timer",
          """{"type":"chapters","count":4}""",
        )
      }

      every { sharedPreferences.getString("default_sleep_timer", null) } returns """{"type":"chapters","count":4}"""
      val reEncoded = adapter.toJson(preferences.exportSettings())
      assertTrue(reEncoded.contains(""""defaultSleepTimerType":"chapters""""))
      assertTrue(reEncoded.contains(""""defaultSleepTimerCount":4"""))
    }

    @Test
    fun `saves default sleep timer duration option with minutes`() {
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "duration", defaultSleepTimerMinutes = 20))

      verify {
        editor.putString(
          "default_sleep_timer",
          match { it.contains("duration") && it.contains("20") },
        )
      }
    }

    @Test
    fun `saves default sleep timer smart option`() {
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "smart"))

      verify {
        editor.putString("default_sleep_timer", """{"type":"smart"}""")
      }
    }

    @Test
    fun `skips default sleep timer when type is absent`() {
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = null))
      verify(exactly = 0) { editor.putString("default_sleep_timer", any()) }
      verify(exactly = 0) { editor.remove("default_sleep_timer") }
    }

    @Test
    fun `ignores invalid or incomplete default sleep timer without wiping existing preference`() {
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "unknown_future_timer"))
      preferences.importSettings(SettingsBackup(defaultSleepTimerType = "duration", defaultSleepTimerMinutes = null))

      verify(exactly = 0) { editor.putString("default_sleep_timer", any()) }
      verify(exactly = 0) { editor.remove("default_sleep_timer") }
    }

    @Test
    fun `saves rewind on pause settings`() {
      preferences.importSettings(SettingsBackup(rewindOnPause = RewindOnPauseSettings(enabled = true, seconds = 10)))

      verify { editor.putString("rewind_on_pause_settings", """{"enabled":true,"seconds":10}""") }
    }

    @Test
    fun `skips rewind on pause settings when absent`() {
      preferences.importSettings(SettingsBackup())

      verify(exactly = 0) { editor.putString("rewind_on_pause_settings", any()) }
    }

    @Test
    fun `saves sleep timer settings`() {
      val jsonSlot = slot<String>()
      val expected = SleepTimerSettings(fadeEnabled = true, fadeSeconds = 45)

      preferences.importSettings(SettingsBackup(sleepTimerSettings = expected))

      verify { editor.putString("sleep_timer_settings", capture(jsonSlot)) }
      assertEquals(expected, moshi.adapter(SleepTimerSettings::class.java).fromJson(jsonSlot.captured))
    }

    @Test
    fun `round trips an off projection cap`() {
      val jsonSlot = slot<String>()

      preferences.importSettings(SettingsBackup(sleepTimerSettings = SleepTimerSettings(maxProjectionEnabled = false)))

      verify { editor.putString("sleep_timer_settings", capture(jsonSlot)) }
      assertEquals(false, moshi.adapter(SleepTimerSettings::class.java).fromJson(jsonSlot.captured)?.maxProjectionEnabled)
    }

    @Test
    fun `round trips a custom projection cap`() {
      val jsonSlot = slot<String>()

      preferences.importSettings(SettingsBackup(sleepTimerSettings = SleepTimerSettings(maxProjectionMinutes = 240)))

      verify { editor.putString("sleep_timer_settings", capture(jsonSlot)) }
      assertEquals(240, moshi.adapter(SleepTimerSettings::class.java).fromJson(jsonSlot.captured)?.maxProjectionMinutes)
    }

    @Test
    fun `saves clamped smart sleep learned state when present`() {
      val jsonSlot = slot<String>()
      preferences.importSettings(
        SettingsBackup(
          smartSleepLearnedState =
            SmartSleepLearnedState(
              nightstandBaseMinutes = 200,
              darkLuxBoost = 3.5f,
            ),
        ),
      )

      verify { editor.putString("smart_sleep_learned_state", capture(jsonSlot)) }
      val written = moshi.adapter(SmartSleepLearnedState::class.java).fromJson(jsonSlot.captured)
      assertEquals(90, written?.nightstandBaseMinutes)
      assertEquals(2.0f, written?.darkLuxBoost)
    }

    @Test
    fun `imports legacy stock Lissen backup json without smart sleep fields`() {
      val legacyJson =
        """{"schemaVersion":1,"colorScheme":"DARK","defaultSleepTimerType":"duration","defaultSleepTimerMinutes":30,"sleepTimerSettings":{"fadeEnabled":true,"fadeSeconds":30}}"""
      val backup = moshi.adapter(SettingsBackup::class.java).fromJson(legacyJson)!!
      val settingsSlot = slot<String>()

      preferences.importSettings(backup)

      assertNull(backup.smartSleepLearnedState)
      assertEquals(SleepTimerSettings(fadeEnabled = true, fadeSeconds = 30), backup.sleepTimerSettings)
      verify { editor.putString("preferred_color_scheme", "DARK") }
      verify { editor.putString("sleep_timer_settings", capture(settingsSlot)) }
      val saved = moshi.adapter(SleepTimerSettings::class.java).fromJson(settingsSlot.captured)!!
      assertEquals(SleepTimerSettings(fadeEnabled = true, fadeSeconds = 30), saved)
      assertTrue(saved.resetChimeEnabled)
      assertEquals(ResetChimeSound.SOFT_CHIME, saved.resetChimeSound)
      assertEquals(0.35f, saved.resetChimeVolume, 1e-6f)
      verify(exactly = 0) { editor.putString("smart_sleep_learned_state", any()) }
    }

    @Test
    fun `unknown resetChimeSound in backup json falls back to SOFT_CHIME`() {
      val backupJson =
        """{"schemaVersion":1,"colorScheme":"DARK","sleepTimerSettings":{"fadeEnabled":true,"fadeSeconds":30,"resetChimeEnabled":false,"resetChimeSound":"FUTURE_GONG","resetChimeVolume":0.55}}"""
      val backup = moshi.adapter(SettingsBackup::class.java).fromJson(backupJson)!!
      val decodedSettings = requireNotNull(backup.sleepTimerSettings)
      val settingsSlot = slot<String>()

      assertFalse(decodedSettings.resetChimeEnabled)
      assertEquals(ResetChimeSound.SOFT_CHIME, decodedSettings.resetChimeSound)
      assertEquals(0.55f, decodedSettings.resetChimeVolume, 1e-6f)

      preferences.importSettings(backup)
      verify { editor.putString("preferred_color_scheme", "DARK") }
      verify { editor.putString("sleep_timer_settings", capture(settingsSlot)) }
      val saved = moshi.adapter(SleepTimerSettings::class.java).fromJson(settingsSlot.captured)!!
      assertFalse(saved.resetChimeEnabled)
      assertEquals(ResetChimeSound.SOFT_CHIME, saved.resetChimeSound)
      assertEquals(0.55f, saved.resetChimeVolume, 1e-6f)
    }

    @Test
    fun `round trips non-default reset chime settings through backup json`() {
      val custom =
        SleepTimerSettings(
          resetChimeEnabled = false,
          resetChimeSound = ResetChimeSound.WOOD_TAP,
          resetChimeVolume = 0.70f,
        )
      every { sharedPreferences.getString("sleep_timer_settings", null) } returns
        moshi.adapter(SleepTimerSettings::class.java).toJson(custom)

      val exported = preferences.exportSettings()
      val backupAdapter = moshi.adapter(SettingsBackup::class.java)
      val decoded = backupAdapter.fromJson(backupAdapter.toJson(exported))!!
      val settingsSlot = slot<String>()

      preferences.importSettings(decoded)

      verify { editor.putString("sleep_timer_settings", capture(settingsSlot)) }
      val restored = moshi.adapter(SleepTimerSettings::class.java).fromJson(settingsSlot.captured)!!
      assertFalse(restored.resetChimeEnabled)
      assertEquals(ResetChimeSound.WOOD_TAP, restored.resetChimeSound)
      assertEquals(0.70f, restored.resetChimeVolume, 1e-6f)
    }

    @Test
    fun `imports a newer backup that names an unknown library view type`() {
      val newerJson =
        """{"schemaVersion":1,"colorScheme":"DARK","libraryViewSettings":{"type":"SHELF"},"playbackSpeed":1.25}"""

      val backup = moshi.adapter(SettingsBackup::class.java).fromJson(newerJson)!!

      assertEquals(LibraryViewSettings(LibraryViewType.LIST), backup.libraryViewSettings)
      preferences.importSettings(backup)
      verify { editor.putString("preferred_color_scheme", "DARK") }
      verify { editor.putFloat("preferred_playback_speed", 1.25f) }
    }

    @Test
    fun `skips sleep timer fade settings when absent`() {
      preferences.importSettings(SettingsBackup())

      verify(exactly = 0) { editor.putString("sleep_timer_settings", any()) }
    }

    @Test
    fun `enables force cache when true`() {
      preferences.importSettings(SettingsBackup(forceCacheEnabled = true))
      verify { editor.putBoolean("cache_force_enabled", true) }
    }

    @Test
    fun `disables force cache when false`() {
      preferences.importSettings(SettingsBackup(forceCacheEnabled = false))
      verify { editor.putBoolean("cache_force_enabled", false) }
    }

    @Test
    fun `leaves force cache untouched when absent`() {
      preferences.importSettings(SettingsBackup(forceCacheEnabled = null))
      verify(exactly = 0) { editor.putBoolean("cache_force_enabled", any()) }
    }

    @Test
    fun `saves custom headers and local urls when present`() {
      val headers = listOf(ServerRequestHeader(name = "X-Token", value = "abc"))
      val urls = listOf(LocalUrl(route = "http://192.168.1.1"))

      preferences.importSettings(SettingsBackup(customHeaders = headers, localUrls = urls))

      verify { editor.putString("custom_headers", match { it.contains("X-Token") }) }
      verify { editor.putString("local_urls", match { it.contains("192.168.1.1") }) }
    }

    @Test
    fun `all-null backup writes nothing to preferences`() {
      preferences.importSettings(SettingsBackup())

      verify(exactly = 0) { editor.putString(any(), any()) }
      verify(exactly = 0) { editor.putBoolean(any(), any()) }
      verify(exactly = 0) { editor.putInt(any(), any()) }
      verify(exactly = 0) { editor.putFloat(any(), any()) }
    }

    @Test
    fun `rejects non-finite playbackSpeed and clamps out-of-range finite values to app bounds`() {
      preferences.importSettings(SettingsBackup(playbackSpeed = Float.NaN))
      preferences.importSettings(SettingsBackup(playbackSpeed = Float.POSITIVE_INFINITY))
      preferences.importSettings(SettingsBackup(playbackSpeed = Float.NEGATIVE_INFINITY))
      verify(exactly = 0) { editor.putFloat("preferred_playback_speed", any()) }

      preferences.importSettings(SettingsBackup(playbackSpeed = 0.0f))
      verify { editor.putFloat("preferred_playback_speed", 0.5f) }

      preferences.importSettings(SettingsBackup(playbackSpeed = -2.0f))
      verify(exactly = 2) { editor.putFloat("preferred_playback_speed", 0.5f) }

      preferences.importSettings(SettingsBackup(playbackSpeed = 99.0f))
      verify { editor.putFloat("preferred_playback_speed", 3.0f) }
    }

    @Test
    fun `clamps volumeBoost, seekTime, equalizer, downloadChaptersCount, and sleep timer minutes`() {
      preferences.importSettings(
        SettingsBackup(
          volumeBoost = -5,
          seekTime = SeekTime(rewind = 0, forward = 99_999),
          equalizer = EqualizerSettings(gains = List(64) { if (it % 2 == 0) 99 else -99 }),
          downloadChaptersCount = Int.MAX_VALUE,
          defaultSleepTimerType = "duration",
          defaultSleepTimerMinutes = -10,
        ),
      )

      verify { editor.putInt("volume_boost", 0) }
      verify {
        editor.putString(
          "preferred_seek_time",
          match { it.contains("\"rewind\":1") && it.contains("\"forward\":600") },
        )
      }
      val equalizerSlot = slot<String>()
      verify { editor.putString("equalizer", capture(equalizerSlot)) }
      val savedEq = moshi.adapter(EqualizerSettings::class.java).fromJson(equalizerSlot.captured)!!
      assertEquals(32, savedEq.gains.size)
      assertTrue(savedEq.gains.all { it in -30..30 })
      verify { editor.putInt("download_chapters_count", 1_000) }
      verify(exactly = 0) { editor.putString("default_sleep_timer", any()) }

      preferences.importSettings(
        SettingsBackup(
          volumeBoost = 100,
          downloadChaptersCount = 0,
          defaultSleepTimerType = "duration",
          defaultSleepTimerMinutes = 5_000,
        ),
      )
      verify { editor.putInt("volume_boost", 25) }
      verify { editor.putInt("download_chapters_count", 1) }
      verify { editor.putString("default_sleep_timer", """{"type":"duration","minutes":1440}""") }
    }

    @Test
    fun `sanitizes userAgent by stripping CTL and non-ASCII, capping length, and ignoring blank values`() {
      preferences.importSettings(SettingsBackup(userAgent = "\r\n\u0000  "))
      verify(exactly = 0) { editor.putString("user_agent", any()) }

      val overlong = "Lissen🎧/1.0\r\nX-Injected:1 " + "a".repeat(600)
      val uaSlot = slot<String>()
      preferences.importSettings(SettingsBackup(userAgent = overlong))
      verify { editor.putString("user_agent", capture(uaSlot)) }
      assertEquals(512, uaSlot.captured.length)
      assertTrue(uaSlot.captured.startsWith("Lissen/1.0X-Injected:1 "))
      assertTrue(uaSlot.captured.all { it == '\t' || it in '\u0020'..'\u007E' })
    }

    @Test
    fun `cleans deduplicates and caps customHeaders to 50 valid entries`() {
      val untrustedHeaders =
        listOf(
          ServerRequestHeader(name = "X-Valid\r\n", value = "token-1"),
          ServerRequestHeader(name = "X-Valid", value = "duplicate-ignored"),
          ServerRequestHeader(name = "   ", value = "dropped"),
          ServerRequestHeader(name = "X-EmptyVal", value = "\r\n "),
        ) + (1..60).map { ServerRequestHeader(name = "X-Extra-$it", value = "v$it") }

      val headersSlot = slot<String>()
      preferences.importSettings(SettingsBackup(customHeaders = untrustedHeaders))
      verify { editor.putString("custom_headers", capture(headersSlot)) }

      val headersType = Types.newParameterizedType(List::class.java, ServerRequestHeader::class.java)
      val saved = moshi.adapter<List<ServerRequestHeader>>(headersType).fromJson(headersSlot.captured)!!
      assertEquals(50, saved.size)
      assertEquals("X-Valid", saved.first().name)
      assertEquals("token-1", saved.first().value)
    }

    @Test
    fun `preserves spaces and punctuation in imported customHeader values while stripping CTL injection chars and sanitizing names`() {
      val headersToImport =
        listOf(
          ServerRequestHeader(name = "Authorization", value = "Bearer abc.def-123"),
          ServerRequestHeader(name = "Cookie", value = "session=a/b==; theme=dark"),
          ServerRequestHeader(name = "X-Injected\r\n", value = "  val:1+2_3\r\nEvil: header\u0000\u007F  "),
          ServerRequestHeader(name = "X Bad:Name", value = "Basic dXNlcjpwYXNz=="),
        )

      val headersSlot = slot<String>()
      preferences.importSettings(SettingsBackup(customHeaders = headersToImport))
      verify { editor.putString("custom_headers", capture(headersSlot)) }

      val headersType = Types.newParameterizedType(List::class.java, ServerRequestHeader::class.java)
      val saved = moshi.adapter<List<ServerRequestHeader>>(headersType).fromJson(headersSlot.captured)!!
      assertEquals(
        listOf(
          "Authorization" to "Bearer abc.def-123",
          "Cookie" to "session=a/b==; theme=dark",
          "X-Injected" to "val:1+2_3Evil: header",
          "XBadName" to "Basic dXNlcjpwYXNz==",
        ),
        saved.map { it.name to it.value },
      )
    }

    @Test
    fun `filters localUrls to valid private or LAN http-https routes without userinfo and caps at 20`() {
      val mixedUrls =
        listOf(
          // Malicious / public Internet routes that MUST be rejected:
          LocalUrl(route = "https://attacker.example"),
          LocalUrl(route = "https://evil.com:8443/abs"),
          LocalUrl(route = "http://8.8.8.8:13378"),
          LocalUrl(route = "http://172.15.255.1:13378"),
          LocalUrl(route = "http://172.32.0.1:13378"),
          LocalUrl(route = "http://192.168.1.1.attacker.com"),
          LocalUrl(route = "http://[::ffff:8.8.8.8]:13378"),
          LocalUrl(route = "http://[2001:4860:4860::8888]:13378"),
          LocalUrl(route = "ftp://192.168.1.10:21"),
          LocalUrl(route = "file:///etc/passwd"),
          LocalUrl(route = "http://user:pass@192.168.1.10:13378"),
          LocalUrl(route = "http://0x08080808:13378"),
          LocalUrl(route = "https://0x5dffd822:8443"),
          LocalUrl(route = "http://0X5DFFD822.:8443"),
          LocalUrl(route = "http://134744072:13378"),
          LocalUrl(route = "http://01002004010:13378"),
          // Legitimate LAN / private routes that MUST be accepted:
          LocalUrl(route = "http://192.168.1.50:13378"),
          LocalUrl(route = "http://10.0.0.5:13378"),
          LocalUrl(route = "http://172.16.0.1:13378"),
          LocalUrl(route = "http://172.31.255.254:13378"),
          LocalUrl(route = "http://127.0.0.1:13378"),
          LocalUrl(route = "http://169.254.10.20:13378"),
          LocalUrl(route = "http://100.100.10.20:13378"),
          LocalUrl(route = "http://[::1]:13378"),
          LocalUrl(route = "http://[fd12:3456::1]:13378"),
          LocalUrl(route = "http://[fe80::1]:13378"),
          LocalUrl(route = "https://abs.home.arpa:8443"),
          LocalUrl(route = "https://abs.internal.lan:8443"),
          LocalUrl(route = "http://abs.local:13378"),
          LocalUrl(route = "http://abs.internal:13378"),
          LocalUrl(route = "http://audiobookshelf:13378"),
        ) + (1..25).map { LocalUrl(route = "http://192.168.2.$it:13378") }

      val urlsSlot = slot<String>()
      preferences.importSettings(SettingsBackup(localUrls = mixedUrls))
      verify { editor.putString("local_urls", capture(urlsSlot)) }

      val urlsType = Types.newParameterizedType(List::class.java, LocalUrl::class.java)
      val saved = moshi.adapter<List<LocalUrl>>(urlsType).fromJson(urlsSlot.captured)!!
      assertEquals(20, saved.size)
      val routes = saved.map { it.route }
      assertTrue(
        routes.none { route ->
          val lower = route.lowercase()
          "attacker" in lower ||
            "evil.com" in lower ||
            "8.8.8.8" in lower ||
            "172.15." in lower ||
            "172.32." in lower ||
            "0x08080808" in lower ||
            "0x5dffd822" in lower ||
            "134744072" in lower ||
            "01002004010" in lower
        },
      )
      assertTrue(routes.any { it.startsWith("http://192.168.1.50:13378") })
      assertTrue(routes.any { it.startsWith("https://abs.home.arpa:8443") })
      assertTrue(routes.any { it.startsWith("https://abs.internal.lan:8443") })
      assertTrue(routes.any { it.startsWith("http://[fd12:3456::1]:13378") })
      assertTrue(routes.any { it.startsWith("http://audiobookshelf:13378") })
    }

    @Test
    fun `rejects single-integer hex octal and decimal IPv4 localUrls on import`() {
      val disallowedRoutes =
        listOf(
          "http://0x08080808:13378",
          "https://0x5dffd822:8443",
          "http://0X5DFFD822.:8443",
          "http://134744072:13378",
          "http://01002004010:13378",
        )
      disallowedRoutes.forEach { route ->
        assertFalse(
          SettingsBackupManager.isSafeImportedLocalUrl(route),
          "Expected $route to be rejected",
        )
      }

      val urlsSlot = slot<String>()
      preferences.importSettings(SettingsBackup(localUrls = disallowedRoutes.map { LocalUrl(route = it) }))
      verify { editor.putString("local_urls", capture(urlsSlot)) }

      val urlsType = Types.newParameterizedType(List::class.java, LocalUrl::class.java)
      val saved = moshi.adapter<List<LocalUrl>>(urlsType).fromJson(urlsSlot.captured)!!
      assertTrue(saved.isEmpty())
    }
  }
}
