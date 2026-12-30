package org.grakovne.lissen.channel.audiobookshelf.common.api

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import org.grakovne.lissen.channel.audiobookshelf.AudiobookshelfHostProvider
import org.grakovne.lissen.channel.audiobookshelf.Host
import org.grakovne.lissen.channel.audiobookshelf.HostType
import org.grakovne.lissen.channel.audiobookshelf.common.client.AudiobookshelfApiClient
import org.grakovne.lissen.channel.audiobookshelf.common.converter.LoginResponseConverter
import org.grakovne.lissen.channel.common.ApiClient
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.common.NetworkService
import org.grakovne.lissen.domain.UserAccount
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import retrofit2.Response
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AudioBookShelfApiService
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val hostProvider: AudiobookshelfHostProvider,
    private val session: SessionPreferences,
    private val connection: ConnectionPreferences,
    private val requestHeadersProvider: RequestHeadersProvider,
    private val loginResponseConverter: LoginResponseConverter,
    private val conditionalCache: ConditionalCache,
    private val networkService: NetworkService,
    private val apiHttpCache: ApiHttpCache,
    private val refreshScope: RefreshScope,
  ) {
    private var cachedConfig: ClientConfig? = null
    private var clientCache: ChannelClients? = null

    internal var clientFactory: (Host?) -> ChannelClients? = ::createClients

    private val mutex = Mutex()

    suspend fun <T> makeRequest(apiCall: suspend (client: AudiobookshelfApiClient) -> Response<T>): OperationResult<T> =
      makeRequest(idempotent = false, apiCall = apiCall)

    suspend fun <T> makeRequest(
      idempotent: Boolean,
      apiCall: suspend (client: AudiobookshelfApiClient) -> Response<T>,
    ): OperationResult<T> =
      executeWithRetry(
        idempotent = idempotent,
        networkError = { OperationResult.Error(OperationError.NetworkError) },
        call = { clients ->
          safeApiCall(connection, inMemoryCacheFor(clients)) { apiCall.invoke(clients.api) }
        },
      )

    suspend fun refreshAccessToken(): Boolean = refreshToken(session.getAccessToken())

    private fun inMemoryCacheFor(clients: ChannelClients): ConditionalCache? = if (clients.http.cache == null) conditionalCache else null

    private suspend fun <R> executeWithRetry(
      idempotent: Boolean = false,
      networkError: () -> R,
      call: suspend (clients: ChannelClients) -> R,
    ): R {
      val accessToken = session.getAccessToken()

      val resolved = getResolvedClients() ?: return networkError()
      val initialClients = resolved.clients
      val initialHost = resolved.host
      val initialGeneration = resolved.networkGeneration
      val hadAlternateHost = initialHost?.type == HostType.INTERNAL && !session.getHost().isNullOrBlank()

      var result = call.invoke(initialClients)

      if (failureCode(result) == OperationError.NetworkError) {
        if (hadAlternateHost) {
          val switched = hostProvider.fallbackToExternalHost(initialHost, initialGeneration)
          if (switched && idempotent) {
            result =
              getClients()
                ?.let { call.invoke(it) }
                ?: return networkError()
          }
        } else {
          hostProvider.invalidateInternalHost()
        }
      }

      if (failureCode(result) == OperationError.Unauthorized) {
        Timber.d("Request returned 401, refreshing token and retrying")
        refreshToken(accessToken)

        return getClients()
          ?.let { call.invoke(it) }
          ?: networkError()
      }

      return result
    }

    private fun <R> failureCode(result: R): OperationError? =
      when (result) {
        is OperationResult.Error<*> -> result.code
        else -> null
      }

    private suspend fun refreshToken(usedAccessToken: String?): Boolean =
      mutex.withLock {
        val currentAccess = session.getAccessToken()
        if (currentAccess != usedAccessToken) {
          Timber.d("Access token already refreshed by a concurrent request, skipping refresh")
          return@withLock !currentAccess.isNullOrBlank()
        }

        val currentToken = session.getRefreshToken() ?: return@withLock false

        val refreshResult =
          getClients()
            ?.let { clients ->
              safeApiCall(connection, inMemoryCacheFor(clients)) { clients.api.refreshToken(currentToken) }
            }?.map { loginResponseConverter.apply(it) }
            ?: return@withLock false

        when (refreshResult) {
          is OperationResult.Error<*> -> {
            Timber.d("Refresh token update failed: code=${refreshResult.code}")
            if (refreshResult.code == OperationError.Unauthorized) {
              session.clearCredentials()
            }
            false
          }

          is OperationResult.Success<UserAccount> -> {
            Timber.d(
              "Refresh token updated: hasAccessToken=${refreshResult.data.accessToken != null}, hasRefreshToken=${refreshResult.data.refreshToken != null}",
            )

            refreshResult.data.refreshToken?.let { session.saveRefreshToken(it) }
            refreshResult.data.accessToken?.let { session.saveAccessToken(it) }
            !session.getAccessToken().isNullOrBlank()
          }
        }
      }

    suspend fun provideHttpClient(): OkHttpClient? = getClients()?.downloadHttp

    private data class ResolvedClients(
      val clients: ChannelClients,
      val host: Host?,
      val networkGeneration: Long,
    )

    private suspend fun getClients(): ChannelClients? = getResolvedClients()?.clients

    private suspend fun getResolvedClients(): ResolvedClients? {
      val resolvedHost = hostProvider.resolveHost()
      val networkGeneration = networkService.getNetworkGeneration()
      val config =
        ClientConfig(
          host = resolvedHost,
          headers = requestHeadersProvider.fetchRequestHeaders().map { it.name to it.value },
          bypassSsl = connection.getSslBypass(),
          clientCertAlias = connection.getClientCertAlias(),
        )

      synchronized(this) {
        clientCache
          ?.takeIf { config == cachedConfig }
          ?.let { return ResolvedClients(it, config.host, networkGeneration) }

        return clientFactory(config.host)
          ?.also {
            clientCache = it
            cachedConfig = config
          }?.let { ResolvedClients(it, config.host, networkGeneration) }
      }
    }

    private fun createClients(resolvedHost: Host?): ChannelClients? {
      val host = resolvedHost?.url
      val headers = requestHeadersProvider.fetchRequestHeaders()

      if (host.isNullOrBlank()) {
        return null
      }

      val client =
        ApiClient(
          host = host,
          session = session,
          connection = connection,
          requestHeaders = headers,
          context = context,
          cache = apiHttpCache.cache,
          refreshScope = refreshScope,
          networkAvailable = { networkService.isNetworkAvailable() },
          hasAlternateHost = { resolvedHost.type == HostType.INTERNAL && !session.getHost().isNullOrBlank() },
          cacheResponses = true,
        )

      val api =
        client
          .retrofit
          ?.create(AudiobookshelfApiClient::class.java)
          ?: return null

      return ChannelClients(api = api, http = client.httpClient)
    }

    internal data class ClientConfig(
      val host: Host?,
      val headers: List<Pair<String, String>>,
      val bypassSsl: Boolean,
      val clientCertAlias: String?,
    )

    internal data class ChannelClients(
      val api: AudiobookshelfApiClient,
      val http: OkHttpClient,
      val downloadHttp: OkHttpClient =
        http
          .newBuilder()
          .cache(null)
          .connectTimeout(DOWNLOAD_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
          .readTimeout(DOWNLOAD_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
          .build(),
    )

    private companion object {
      const val DOWNLOAD_CONNECT_TIMEOUT_SECONDS = 20L
      const val DOWNLOAD_READ_TIMEOUT_SECONDS = 30L
    }
  }
