package org.grakovne.lissen.channel.audiobookshelf

import androidx.annotation.Keep
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.grakovne.lissen.channel.audiobookshelf.common.RouteProbe
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AudiobookshelfHostProvider
  @Inject
  constructor(
    private val session: SessionPreferences,
    private val connection: ConnectionPreferences,
    private val networkService: NetworkService,
    private val routeProbe: RouteProbe,
  ) {
    private val probing = Mutex()
    private val decision = AtomicReference<Decision?>(null)

    fun provideHost(): Host? {
      val external = externalHost() ?: return null
      val key = probeKey(external)

      return decidedHost(key)
        ?: offlineRetainedHost(external, key.routes)
        ?: external
    }

    suspend fun resolveHost(): Host? {
      val external = externalHost() ?: return null
      val initialKey = probeKey(external)

      decidedHost(initialKey)?.let { return it }
      if (!networkService.isNetworkAvailable()) {
        return offlineRetainedHost(external, initialKey.routes) ?: external
      }

      return probing.withLock {
        val key = probeKey(external)

        decidedHost(key)
          ?: if (!networkService.isNetworkAvailable()) {
            offlineRetainedHost(external, key.routes) ?: external
          } else {
            probe(external).also { decision.set(Decision(key, it)) }
          }
      }
    }

    // Forces a re-probe; invalidation alone could be lost to a probe already in flight.
    suspend fun reprobeHost(): Host? {
      val external = externalHost() ?: return null
      if (!networkService.isNetworkAvailable()) {
        return offlineRetainedHost(external, probeKey(external).routes) ?: external
      }

      return probing.withLock {
        val key = probeKey(external)

        if (!networkService.isNetworkAvailable()) {
          offlineRetainedHost(external, key.routes) ?: external
        } else {
          probe(external).also { decision.set(Decision(key, it)) }
        }
      }
    }

    fun invalidateInternalHost() {
      val current = decision.get() ?: return
      if (current.host.type != HostType.INTERNAL) return
      if (!networkService.isNetworkAvailable()) return

      if (decision.compareAndSet(current, null)) {
        Timber.d("Dropping the internal host: a request over it could not be delivered")
      }
    }

    fun fallbackToExternalHost(
      failedHost: Host? = null,
      failedGeneration: Long? = null,
    ): Boolean {
      if (!networkService.isNetworkAvailable()) return false
      val external = externalHost() ?: return false
      val expectedKey = probeKey(external)
      if (failedGeneration != null && expectedKey.networkGeneration != failedGeneration) return false

      while (true) {
        val current = decision.get() ?: return false
        if (current.key != expectedKey) return false
        if (current.host.type != HostType.INTERNAL) {
          return failedHost != null && failedHost.type == HostType.INTERNAL && current.host == external
        }
        if (failedHost != null && current.host != failedHost) return false

        if (decision.compareAndSet(current, Decision(expectedKey, external))) {
          Timber.d("Falling back from internal host to external host")
          return true
        }
      }
    }

    fun hasAlternateHost(): Boolean = externalHost() != null && decision.get()?.host?.type == HostType.INTERNAL

    private fun decidedHost(key: ProbeKey): Host? = decision.get()?.takeIf { it.key == key }?.host

    private fun offlineRetainedHost(
      external: Host,
      routes: Set<String>,
    ): Host? {
      if (networkService.isNetworkAvailable()) return null
      val current = decision.get() ?: return null
      if (current.key.externalUrl != external.url) return null
      return when (current.host.type) {
        HostType.INTERNAL -> current.host.takeIf { it.url in routes }
        HostType.EXTERNAL -> current.host
      }
    }

    private suspend fun probe(external: Host): Host {
      val routes = connection.getLocalUrls()

      if (!networkService.isNetworkAvailable()) {
        return offlineRetainedHost(external, routes.map { it.route }.toSet()) ?: external
      }

      if (routes.isEmpty() || !networkService.reachesPrivateAddresses()) {
        return external
      }

      return routeProbe
        .firstServing(routes)
        ?.let { Host.internal(it.route) }
        ?.also { Timber.d("Using internal host: ${it.url}") }
        ?: external
    }

    private fun probeKey(external: Host) =
      ProbeKey(
        externalUrl = external.url,
        networkGeneration = networkService.getNetworkGeneration(),
        routes = connection.getLocalUrls().map { it.route }.toSet(),
      )

    private fun externalHost(): Host? = session.getHost()?.let(Host.Companion::external)

    private data class Decision(
      val key: ProbeKey,
      val host: Host,
    )

    private data class ProbeKey(
      val externalUrl: String,
      val networkGeneration: Long,
      val routes: Set<String>,
    )
  }

@Keep
enum class HostType {
  INTERNAL,
  EXTERNAL,
}

data class Host(
  val url: String,
  val type: HostType,
) {
  companion object {
    fun external(url: String) = Host(url, HostType.EXTERNAL)

    fun internal(url: String) = Host(url, HostType.INTERNAL)
  }
}
