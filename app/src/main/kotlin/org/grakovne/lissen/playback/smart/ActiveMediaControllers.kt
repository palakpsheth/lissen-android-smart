package org.grakovne.lissen.playback.smart

import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ActiveMediaControllers
  @Inject
  constructor() {
    private val connectedPackages: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun onConnected(packageName: String) {
      if (packageName.isNotBlank()) {
        connectedPackages.add(packageName)
      }
    }

    fun onDisconnected(packageName: String) {
      connectedPackages.remove(packageName)
    }

    fun isAndroidAutoConnected(): Boolean = connectedPackages.any(::isAutomotivePackage)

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
