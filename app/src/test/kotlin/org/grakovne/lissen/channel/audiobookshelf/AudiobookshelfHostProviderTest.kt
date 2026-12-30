package org.grakovne.lissen.channel.audiobookshelf

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.grakovne.lissen.channel.audiobookshelf.common.RouteProbe
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.domain.connection.LocalUrl
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AudiobookshelfHostProviderTest {
  private val session = mockk<SessionPreferences>()
  private val connection = mockk<ConnectionPreferences>()
  private val networkService = mockk<NetworkService>()
  private val routeProbe = mockk<RouteProbe>()

  private lateinit var provider: AudiobookshelfHostProvider

  private val external = "https://external.example"
  private val route = LocalUrl(route = "http://192.168.1.5:13378/")

  @BeforeEach
  fun setUp() {
    every { session.getHost() } returns external
    every { connection.getLocalUrls() } returns listOf(route)
    every { networkService.isNetworkAvailable() } returns true
    every { networkService.reachesPrivateAddresses() } returns true
    every { networkService.getNetworkGeneration() } returns 1L
    serving(route)

    provider = AudiobookshelfHostProvider(session, connection, networkService, routeProbe)
  }

  @Test
  fun `returns null without a configured server`() {
    every { session.getHost() } returns null

    assertNull(resolveHost())
    assertNull(provider.provideHost())
  }

  @Test
  fun `serves the external server when no local addresses are configured`() {
    every { connection.getLocalUrls() } returns emptyList()

    assertEquals(Host.external(external), resolveHost())
    assertProbed(times = 0)
  }

  @Test
  fun `does not ask local addresses on a network that cannot reach them`() {
    every { networkService.reachesPrivateAddresses() } returns false

    assertEquals(Host.external(external), resolveHost())
    assertProbed(times = 0)
  }

  @Test
  fun `uses the local address the server serves on`() {
    assertEquals(Host.internal(route.route), resolveHost())
  }

  @Test
  fun `falls back to the external server when no local address serves`() {
    serving(null)

    assertEquals(Host.external(external), resolveHost())
  }

  @Test
  fun `probes once while the network stays the same`() {
    repeat(5) { resolveHost() }

    assertProbed(times = 1)
  }

  @Test
  fun `shares one probe between concurrent requests`() =
    runTest {
      val answer = CompletableDeferred<LocalUrl?>()
      coEvery { routeProbe.firstServing(any()) } coAnswers { answer.await() }

      val requests = List(5) { async { provider.resolveHost() } }
      testScheduler.advanceUntilIdle()
      answer.complete(route)

      assertEquals(List(5) { Host.internal(route.route) }, requests.awaitAll())
      assertProbed(times = 1)
    }

  @Test
  fun `probes again when the default network changed`() {
    resolveHost()
    every { networkService.getNetworkGeneration() } returns 2L
    resolveHost()

    assertProbed(times = 2)
  }

  @Test
  fun `probes again when the configured addresses changed`() {
    resolveHost()
    every { connection.getLocalUrls() } returns listOf(LocalUrl(route = "http://192.168.1.9:13378/"))
    resolveHost()

    assertProbed(times = 2)
  }

  @Test
  fun `uses the new external server after the configured host changed`() {
    serving(null)
    assertEquals(Host.external(external), resolveHost())

    every { session.getHost() } returns "https://new.example"

    assertEquals(Host.external("https://new.example"), resolveHost())
    assertEquals(Host.external("https://new.example"), provider.provideHost())
    assertProbed(times = 2)
  }

  @Test
  fun `re-probes after the configured host changed when an internal host was cached`() {
    assertEquals(Host.internal(route.route), resolveHost())

    every { session.getHost() } returns "https://new.example"

    assertEquals(Host.internal(route.route), resolveHost())
    assertProbed(times = 2)
  }

  @Test
  fun `reprobeHost stores the decision under the new host`() {
    assertEquals(Host.internal(route.route), resolveHost())

    every { session.getHost() } returns "https://new.example"

    assertEquals(Host.internal(route.route), reprobeHost())
    assertEquals(Host.internal(route.route), provider.provideHost())
    assertProbed(times = 2)
  }

  @Test
  fun `serves the new external server synchronously after the configured host changed`() {
    resolveHost()

    every { session.getHost() } returns "https://new.example"

    assertEquals(Host.external("https://new.example"), provider.provideHost())
    assertProbed(times = 1)
  }

  @Test
  fun `probes again after a request over the internal host could not be delivered`() {
    resolveHost()
    provider.invalidateInternalHost()
    resolveHost()

    assertProbed(times = 2)
  }

  @Test
  fun `keeps the external host after a request over it could not be delivered`() {
    serving(null)

    resolveHost()
    provider.invalidateInternalHost()
    resolveHost()

    assertProbed(times = 1)
  }

  @Test
  fun `reprobeHost probes again even when the current decision matches`() {
    serving(null)
    assertEquals(Host.external(external), resolveHost())

    serving(route)

    assertEquals(Host.internal(route.route), reprobeHost())
    assertProbed(times = 2)
  }

  @Test
  fun `a probe in flight cannot overwrite a reprobe`() =
    runTest {
      val inFlight = CompletableDeferred<LocalUrl?>()
      var probes = 0
      coEvery { routeProbe.firstServing(any()) } coAnswers {
        probes++
        if (probes == 1) inFlight.await() else route
      }

      val stale = async { provider.resolveHost() }
      testScheduler.advanceUntilIdle()
      val reprobe = async { provider.reprobeHost() }
      testScheduler.advanceUntilIdle()

      inFlight.complete(null)
      testScheduler.advanceUntilIdle()

      assertEquals(Host.external(external), stale.await())
      assertEquals(Host.internal(route.route), reprobe.await())
      assertEquals(Host.internal(route.route), provider.provideHost())
      assertProbed(times = 2)
    }

  @Test
  fun `serves the resolved host synchronously`() {
    resolveHost()

    assertEquals(Host.internal(route.route), provider.provideHost())
  }

  @Test
  fun `serves the external server synchronously before anything was resolved`() {
    assertEquals(Host.external(external), provider.provideHost())
    assertProbed(times = 0)
  }

  @Test
  fun `serves the external server synchronously once the internal host was invalidated`() {
    resolveHost()

    provider.invalidateInternalHost()

    assertEquals(Host.external(external), provider.provideHost())
  }

  @Test
  fun `serves the external server synchronously after the network changed`() {
    resolveHost()

    every { networkService.getNetworkGeneration() } returns 2L

    assertEquals(Host.external(external), provider.provideHost())
  }

  @Test
  fun `serves the external server synchronously after the address was removed`() {
    resolveHost()

    every { connection.getLocalUrls() } returns emptyList()

    assertEquals(Host.external(external), provider.provideHost())
  }

  @Test
  fun `drops the local address once it stops serving`() {
    resolveHost()

    every { networkService.getNetworkGeneration() } returns 2L
    serving(null)

    assertEquals(Host.external(external), resolveHost())
    assertEquals(Host.external(external), provider.provideHost())
  }

  @Test
  fun `hasAlternateHost is true only while an internal route is active alongside an external host`() {
    assertFalse(provider.hasAlternateHost())

    resolveHost()
    assertTrue(provider.hasAlternateHost())

    provider.invalidateInternalHost()
    assertFalse(provider.hasAlternateHost())

    serving(null)
    resolveHost()
    assertFalse(provider.hasAlternateHost())
  }

  @Test
  fun `keeps the last active internal host while offline instead of flipping to external`() {
    assertEquals(Host.internal(route.route), resolveHost())

    every { networkService.isNetworkAvailable() } returns false
    every { networkService.reachesPrivateAddresses() } returns false
    every { networkService.getNetworkGeneration() } returns 2L

    assertEquals(Host.internal(route.route), provider.provideHost())
    assertEquals(Host.internal(route.route), resolveHost())
    assertEquals(Host.internal(route.route), reprobeHost())

    // Offline cache misses report NetworkError; they must not discard the cached LAN host key.
    provider.invalidateInternalHost()
    assertEquals(Host.internal(route.route), provider.provideHost())
    assertEquals(Host.internal(route.route), resolveHost())
    assertProbed(times = 1)
  }

  @Test
  fun `switches back to external when network returns without private address reachability`() {
    assertEquals(Host.internal(route.route), resolveHost())

    every { networkService.isNetworkAvailable() } returns false
    every { networkService.reachesPrivateAddresses() } returns false
    every { networkService.getNetworkGeneration() } returns 2L
    assertEquals(Host.internal(route.route), resolveHost())

    every { networkService.isNetworkAvailable() } returns true
    every { networkService.reachesPrivateAddresses() } returns false
    assertEquals(Host.external(external), resolveHost())
    assertEquals(Host.external(external), provider.provideHost())
    assertProbed(times = 1)
  }

  @Test
  fun `offline falls back to external when no host was resolved or local routes were removed`() {
    every { networkService.isNetworkAvailable() } returns false
    every { networkService.reachesPrivateAddresses() } returns false

    assertEquals(Host.external(external), resolveHost())
    assertEquals(Host.external(external), provider.provideHost())
    assertProbed(times = 0)

    every { networkService.isNetworkAvailable() } returns true
    every { networkService.reachesPrivateAddresses() } returns true
    assertEquals(Host.internal(route.route), resolveHost())

    every { networkService.isNetworkAvailable() } returns false
    every { connection.getLocalUrls() } returns emptyList()
    assertEquals(Host.external(external), resolveHost())
    assertEquals(Host.external(external), provider.provideHost())
  }

  @Test
  fun `fallbackToExternalHost pins external host without re-probing internal route until network changes`() {
    assertEquals(Host.internal(route.route), resolveHost())
    assertTrue(provider.hasAlternateHost())
    assertProbed(times = 1)

    assertTrue(provider.fallbackToExternalHost())

    assertFalse(provider.hasAlternateHost())
    assertEquals(Host.external(external), provider.provideHost())
    repeat(3) {
      assertEquals(Host.external(external), resolveHost())
    }
    assertProbed(times = 1)
    assertFalse(provider.fallbackToExternalHost())

    every { networkService.getNetworkGeneration() } returns 2L
    assertEquals(Host.internal(route.route), resolveHost())
    assertProbed(times = 2)
  }

  @Test
  fun `fallbackToExternalHost preserves cached internal host and returns false while offline`() {
    assertEquals(Host.internal(route.route), resolveHost())

    every { networkService.isNetworkAvailable() } returns false
    assertFalse(provider.fallbackToExternalHost())

    assertEquals(Host.internal(route.route), provider.provideHost())
    assertEquals(Host.internal(route.route), resolveHost())
    assertProbed(times = 1)
  }

  @Test
  fun `fallbackToExternalHost rejects stale generation or mismatched host and never logs raw URLs`() {
    val internalHost = Host.internal(route.route)
    assertEquals(internalHost, resolveHost())

    // Network generation advances to 2 and freshly probes healthy INTERNAL
    every { networkService.getNetworkGeneration() } returns 2L
    assertEquals(internalHost, resolveHost())
    assertProbed(times = 2)

    // Delayed timeout from generation 1 must NOT clobber generation 2's INTERNAL decision
    assertFalse(provider.fallbackToExternalHost(failedHost = internalHost, failedGeneration = 1L))
    assertEquals(internalHost, provider.provideHost())

    // Mismatched failedHost must NOT clobber current decision
    assertFalse(provider.fallbackToExternalHost(failedHost = Host.internal("http://192.168.1.99:13378/"), failedGeneration = 2L))
    assertEquals(internalHost, provider.provideHost())

    // Log capture check: fallback log line must contain zero raw URLs
    val loggedMessages = mutableListOf<String>()
    val tree =
      object : timber.log.Timber.Tree() {
        override fun log(
          priority: Int,
          tag: String?,
          message: String,
          t: Throwable?,
        ) {
          loggedMessages += message
        }
      }
    timber.log.Timber.plant(tree)
    try {
      assertTrue(provider.fallbackToExternalHost(failedHost = internalHost, failedGeneration = 2L))
      // Concurrent sibling from same generation 2 also gets true so its idempotent GET retries external without extra log
      assertTrue(provider.fallbackToExternalHost(failedHost = internalHost, failedGeneration = 2L))
      assertEquals(Host.external(external), provider.provideHost())
      assertEquals(listOf("Falling back from internal host to external host"), loggedMessages)
      assertTrue(loggedMessages.none { it.contains("192.168") || it.contains("external.example") })
    } finally {
      timber.log.Timber.uproot(tree)
    }
  }

  private fun resolveHost(): Host? = runBlocking { provider.resolveHost() }

  private fun reprobeHost(): Host? = runBlocking { provider.reprobeHost() }

  private fun serving(route: LocalUrl?) {
    coEvery { routeProbe.firstServing(any()) } returns route
  }

  private fun assertProbed(times: Int) {
    coVerify(exactly = times) { routeProbe.firstServing(any()) }
  }
}
