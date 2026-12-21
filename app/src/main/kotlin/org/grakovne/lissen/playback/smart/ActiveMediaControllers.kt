package org.grakovne.lissen.playback.smart

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ActiveMediaControllers
  @Inject
  constructor() {
    private val connectedPackages = ConcurrentHashMap<String, Int>()

    fun onConnected(packageName: String) {
      if (packageName.isNotBlank()) {
        connectedPackages.merge(packageName, 1, Int::plus)
      }
    }

    fun onDisconnected(packageName: String) {
      if (packageName.isNotBlank()) {
        connectedPackages.computeIfPresent(packageName) { _, count ->
          if (count > 1) count - 1 else null
        }
      }
    }

    fun isAndroidAutoConnected(): Boolean = connectedPackages.keys.any(::isAutomotivePackage)

    fun clear() {
      connectedPackages.clear()
    }

    private companion object {
      private fun isAutomotivePackage(packageName: String): Boolean =
        packageName == "com.google.android.projection.gearhead" ||
          packageName == "com.google.android.gms.car" ||
          packageName == "com.android.car" ||
          packageName.startsWith("com.android.car.") ||
          packageName.startsWith("com.google.android.apps.automotive") ||
          packageName == "com.google.android.embedded.projection"
    }
  }
