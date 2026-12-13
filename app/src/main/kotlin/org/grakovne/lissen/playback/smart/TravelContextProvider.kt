package org.grakovne.lissen.playback.smart

import android.Manifest
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.provider.Settings
import androidx.annotation.VisibleForTesting
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.qualifiers.ApplicationContext
import org.grakovne.lissen.domain.ResolvedSmartSleepThresholds
import org.grakovne.lissen.domain.TravelContextRules
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TravelContextProvider
  @Inject
  constructor(
    @ApplicationContext private val context: Context,
    private val activeMediaControllers: ActiveMediaControllers,
  ) {
    @VisibleForTesting
    internal var sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT }

    @VisibleForTesting
    internal var nowEpochMsProvider: () -> Long = System::currentTimeMillis

    @VisibleForTesting
    internal var isAppInForegroundProvider: () -> Boolean = {
      runCatching {
        ProcessLifecycleOwner
          .get()
          .lifecycle.currentState
          .isAtLeast(Lifecycle.State.STARTED)
      }.getOrDefault(false)
    }

    fun isInCarMode(): Boolean {
      val uiModeManager =
        runCatching {
          context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        }.getOrNull()
      val systemCarMode =
        runCatching {
          uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        }.getOrDefault(false)
      return systemCarMode || activeMediaControllers.isAndroidAutoConnected()
    }

    fun isAirplaneModeOn(): Boolean =
      runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
      }.getOrDefault(false)

    fun hasLocationPermission(): Boolean =
      try {
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
          PackageManager.PERMISSION_GRANTED ||
          ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
          PackageManager.PERMISSION_GRANTED
      } catch (_: Exception) {
        false
      }

    fun hasActivityRecognitionPermission(): Boolean =
      try {
        if (sdkIntProvider() < Build.VERSION_CODES.Q) {
          true
        } else {
          ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
        }
      } catch (_: Exception) {
        false
      }

    fun readPassiveSpeedKmh(): Float? {
      if (!hasLocationPermission()) return null

      return try {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val nowMs = nowEpochMsProvider()
        val passive = lastKnownLocationOrNull(locationManager, LocationManager.PASSIVE_PROVIDER)
        val gps = lastKnownLocationOrNull(locationManager, LocationManager.GPS_PROVIDER)

        val candidate =
          listOfNotNull(passive, gps)
            .filter { isFresh(it, nowMs) && it.hasSpeed() }
            .maxByOrNull { it.time }
            ?: return null

        val speedMetersPerSecond = candidate.speed
        if (!speedMetersPerSecond.isFinite() || speedMetersPerSecond < 0f) return null
        speedMetersPerSecond * METERS_PER_SECOND_TO_KMH
      } catch (_: SecurityException) {
        null
      } catch (_: Exception) {
        null
      }
    }

    fun isDrivingSuppressed(
      resolved: ResolvedSmartSleepThresholds,
      onCellular: Boolean,
      pressureHpa: Float?,
      localGroundHpa: Float?,
      speedKmh: Float? = null,
    ): Boolean {
      val inCarMode = isInCarMode()
      val hasLocation = hasLocationPermission()
      val effectiveSpeedKmh =
        when {
          speedKmh != null -> speedKmh
          resolved.suppressInAndroidAuto && inCarMode -> null
          resolved.suppressAboveSpeedEnabled && hasLocation && isAppInForegroundProvider() -> readPassiveSpeedKmh()
          else -> null
        }

      return TravelContextRules.isDrivingSuppressed(
        resolved = resolved,
        inCarMode = inCarMode,
        hasLocationPermission = hasLocation,
        airplaneMode = isAirplaneModeOn(),
        onCellular = onCellular,
        pressureHpa = pressureHpa,
        localGroundHpa = localGroundHpa,
        speedKmh = effectiveSpeedKmh,
      )
    }

    private fun lastKnownLocationOrNull(
      locationManager: LocationManager,
      provider: String,
    ): Location? =
      try {
        locationManager.getLastKnownLocation(provider)
      } catch (_: SecurityException) {
        null
      } catch (_: IllegalArgumentException) {
        null
      }

    private fun isFresh(
      location: Location,
      nowMs: Long,
    ): Boolean {
      val ageMs = nowMs - location.time
      return ageMs in -MAX_FUTURE_SKEW_MS..MAX_LOCATION_AGE_MS
    }

    private companion object {
      private const val MAX_LOCATION_AGE_MS = 120_000L
      private const val MAX_FUTURE_SKEW_MS = 60_000L
      private const val METERS_PER_SECOND_TO_KMH = 3.6f
    }
  }
