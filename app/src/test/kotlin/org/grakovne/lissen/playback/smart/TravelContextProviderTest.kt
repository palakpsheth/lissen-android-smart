package org.grakovne.lissen.playback.smart

import android.Manifest
import android.app.UiModeManager
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import org.grakovne.lissen.domain.SleepTimerSettings
import org.grakovne.lissen.domain.SmartSleepLearnedState
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.Locale

class TravelContextProviderTest {
  private val uiModeManager = mockk<UiModeManager>(relaxed = true)
  private val locationManager = mockk<LocationManager>(relaxed = true)
  private val contentResolver = mockk<ContentResolver>(relaxed = true)
  private val context =
    mockk<Context>(relaxed = true) {
      every { getSystemService(Context.UI_MODE_SERVICE) } returns uiModeManager
      every { getSystemService(Context.LOCATION_SERVICE) } returns locationManager
      every { contentResolver } returns this@TravelContextProviderTest.contentResolver
    }
  private val activeMediaControllers = ActiveMediaControllers()
  private val resolved = SleepTimerSettings.Default.resolve(SmartSleepLearnedState.Empty)

  private lateinit var provider: TravelContextProvider

  @BeforeEach
  fun setUp() {
    mockkStatic(ContextCompat::class)
    mockkStatic(Settings.Global::class)

    every { uiModeManager.currentModeType } returns Configuration.UI_MODE_TYPE_NORMAL
    every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_DENIED
    every { Settings.Global.getInt(any(), Settings.Global.AIRPLANE_MODE_ON, 0) } returns 0

    provider =
      TravelContextProvider(context, activeMediaControllers).apply {
        nowEpochMsProvider = { NOW_MS }
        sdkIntProvider = { Build.VERSION_CODES.UPSIDE_DOWN_CAKE }
        isAppInForegroundProvider = { true }
      }
  }

  @AfterEach
  fun tearDown() {
    unmockkStatic(ContextCompat::class)
    unmockkStatic(Settings.Global::class)
  }

  @Nested
  inner class SpeedFormatting {
    @Test
    fun `resolves speed unit from unicode measurement override before country fallback`() {
      assertEquals(SpeedUnit.MPH, SpeedUnitFormatter.unitForLocale(Locale.US))
      assertEquals(SpeedUnit.MPH, SpeedUnitFormatter.unitForLocale(Locale.UK))
      assertEquals(SpeedUnit.KMH, SpeedUnitFormatter.unitForLocale(Locale.forLanguageTag("en-US-u-ms-metric")))
      assertEquals(SpeedUnit.KMH, SpeedUnitFormatter.unitForLocale(Locale.GERMANY))
      assertEquals(SpeedUnit.MPH, SpeedUnitFormatter.unitForLocale(Locale.forLanguageTag("de-DE-u-ms-ussystem")))
      assertEquals(SpeedUnit.MPH, SpeedUnitFormatter.unitForLocale(Locale.forLanguageTag("en-CA-u-ms-uksystem")))
      assertEquals(SpeedUnit.MPH, SpeedUnitFormatter.unitForLocale(Locale.forLanguageTag("en-LR")))
      assertEquals(SpeedUnit.MPH, SpeedUnitFormatter.unitForLocale(Locale.forLanguageTag("my-MM")))
      assertEquals(SpeedUnit.KMH, SpeedUnitFormatter.unitForLocale(Locale.CANADA))
    }

    @Test
    fun `formats speed thresholds and round-trips display conversions`() {
      assertEquals("16 mph", SpeedUnitFormatter.formatThreshold(25f, Locale.US))
      assertEquals("16 mph", SpeedUnitFormatter.formatThreshold(25f, Locale.UK))
      assertEquals("25 km/h", SpeedUnitFormatter.formatThreshold(25f, Locale.forLanguageTag("en-US-u-ms-metric")))
      assertEquals("25 km/h", SpeedUnitFormatter.formatThreshold(25f, Locale.GERMANY))

      val displayedMph = SpeedUnitFormatter.kmhToDisplay(25f, SpeedUnit.MPH)
      assertEquals(15.534f, displayedMph, 0.01f)
      assertEquals(25f, SpeedUnitFormatter.displayToKmh(displayedMph, SpeedUnit.MPH), 0.01f)
      assertEquals(25f, SpeedUnitFormatter.kmhToDisplay(25f, SpeedUnit.KMH), 0.001f)
      assertEquals(25f, SpeedUnitFormatter.displayToKmh(25f, SpeedUnit.KMH), 0.001f)
    }
  }

  @Nested
  inner class LocationAndCarMode {
    @Test
    fun `denied location permission never touches LocationManager and falls back to CarMode`() {
      assertFalse(provider.hasLocationPermission())
      assertNull(provider.readPassiveSpeedKmh())
      verify(exactly = 0) { context.getSystemService(Context.LOCATION_SERVICE) }
      verify { locationManager wasNot Called }

      assertFalse(
        provider.isDrivingSuppressed(
          resolved = resolved,
          onCellular = true,
          pressureHpa = null,
          localGroundHpa = null,
        ),
      )

      every { uiModeManager.currentModeType } returns Configuration.UI_MODE_TYPE_CAR
      assertTrue(provider.isInCarMode())
      assertTrue(
        provider.isDrivingSuppressed(
          resolved = resolved,
          onCellular = false,
          pressureHpa = null,
          localGroundHpa = null,
        ),
      )
      verify(exactly = 0) { context.getSystemService(Context.LOCATION_SERVICE) }
      verify { locationManager wasNot Called }
    }

    @Test
    fun `Android Auto media controller connection triggers CarMode suppression without location permission`() {
      activeMediaControllers.onConnected("com.google.android.projection.gearhead")

      assertTrue(provider.isInCarMode())
      assertTrue(
        provider.isDrivingSuppressed(
          resolved = resolved,
          onCellular = false,
          pressureHpa = null,
          localGroundHpa = null,
        ),
      )
      verify { locationManager wasNot Called }
    }

    @Test
    fun `granted location permission reads fresh passive speed and prefers fresher GPS within 120s`() {
      every {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION)
      } returns PackageManager.PERMISSION_GRANTED

      val passive = mockLocation(speedMs = 10f, timeMs = NOW_MS - 60_000L)
      val gps = mockLocation(speedMs = 20f, timeMs = NOW_MS - 15_000L)
      every { locationManager.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) } returns passive
      every { locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) } returns gps

      assertTrue(provider.hasLocationPermission())
      assertEquals(72f, provider.readPassiveSpeedKmh()!!, 0.01f)
      assertTrue(
        provider.isDrivingSuppressed(
          resolved = resolved,
          onCellular = true,
          pressureHpa = 1013f,
          localGroundHpa = 1013f,
        ),
      )
    }

    @Test
    fun `background app state gates passive GPS speed inside isDrivingSuppressed without touching LocationManager`() {
      provider.isAppInForegroundProvider = { false }
      every {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
      } returns PackageManager.PERMISSION_GRANTED
      val gps = mockLocation(speedMs = 25f, timeMs = NOW_MS - 10_000L)
      every { locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) } returns gps

      assertFalse(
        provider.isDrivingSuppressed(
          resolved = resolved,
          onCellular = true,
          pressureHpa = 1013f,
          localGroundHpa = 1013f,
        ),
      )
      verify(exactly = 0) { context.getSystemService(Context.LOCATION_SERVICE) }
      verify { locationManager wasNot Called }
    }

    @Test
    fun `ignores stale location fixes older than 120 seconds and catches SecurityException`() {
      every {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
      } returns PackageManager.PERMISSION_GRANTED

      val stalePassive = mockLocation(speedMs = 25f, timeMs = NOW_MS - 121_000L)
      val staleGps = mockLocation(speedMs = 25f, timeMs = NOW_MS - 180_000L)
      every { locationManager.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) } returns stalePassive
      every { locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) } returns staleGps

      assertNull(provider.readPassiveSpeedKmh())

      val noSpeedFix = mockLocation(speedMs = 25f, timeMs = NOW_MS - 10_000L, hasSpeed = false)
      every { locationManager.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) } returns noSpeedFix
      every { locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) } returns null
      assertNull(provider.readPassiveSpeedKmh())

      every { locationManager.getLastKnownLocation(any()) } throws SecurityException("revoked")
      assertNull(provider.readPassiveSpeedKmh())
      assertFalse(
        provider.isDrivingSuppressed(
          resolved = resolved,
          onCellular = true,
          pressureHpa = null,
          localGroundHpa = null,
        ),
      )
    }

    @Test
    fun `airplane mode exempts flight speed from driving suppression and handles Settings errors safely`() {
      every {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
      } returns PackageManager.PERMISSION_GRANTED
      every { Settings.Global.getInt(contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) } returns 1

      assertTrue(provider.isAirplaneModeOn())
      assertFalse(
        provider.isDrivingSuppressed(
          resolved = resolved,
          onCellular = false,
          pressureHpa = 790f,
          localGroundHpa = 1013f,
          speedKmh = 60f,
        ),
      )

      every { Settings.Global.getInt(any(), any(), any()) } throws RuntimeException("not mocked")
      assertFalse(provider.isAirplaneModeOn())
    }
  }

  @Nested
  inner class ActivityRecognitionPermission {
    @Test
    fun `returns true below Android Q without querying runtime permission`() {
      provider.sdkIntProvider = { Build.VERSION_CODES.P }

      assertTrue(provider.hasActivityRecognitionPermission())
      verify(exactly = 0) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION)
      }
    }

    @Test
    fun `checks ACTIVITY_RECOGNITION permission on Android Q and above`() {
      provider.sdkIntProvider = { Build.VERSION_CODES.Q }
      assertFalse(provider.hasActivityRecognitionPermission())

      every {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION)
      } returns PackageManager.PERMISSION_GRANTED
      assertTrue(provider.hasActivityRecognitionPermission())

      every {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION)
      } throws RuntimeException("boom")
      assertFalse(provider.hasActivityRecognitionPermission())
    }
  }

  private fun mockLocation(
    speedMs: Float,
    timeMs: Long,
    hasSpeed: Boolean = true,
  ): Location =
    mockk {
      every { hasSpeed() } returns hasSpeed
      every { speed } returns speedMs
      every { time } returns timeMs
    }

  private companion object {
    private const val NOW_MS = 1_750_000_000_000L
  }
}
