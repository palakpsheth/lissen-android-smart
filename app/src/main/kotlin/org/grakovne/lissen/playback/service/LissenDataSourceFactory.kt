package org.grakovne.lissen.playback.service

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import org.grakovne.lissen.channel.audiobookshelf.common.api.RequestHeadersProvider
import org.grakovne.lissen.channel.common.createOkHttpClient
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.common.toFileKey
import org.grakovne.lissen.domain.connection.ServerRequestHeader
import org.grakovne.lissen.persistence.preferences.ConnectionPreferences
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import timber.log.Timber
import java.io.IOException
import java.net.URI
import java.util.Locale

private const val CACHE_KEY_HOST_HASH_LENGTH = 12
private const val MAX_CAUSE_CHAIN_DEPTH = 16

@OptIn(UnstableApi::class)
class LissenDataSourceFactory(
  private val baseContext: Context,
  private val mediaCache: Cache,
  private val requestHeadersProvider: RequestHeadersProvider,
  private val session: SessionPreferences,
  private val connection: ConnectionPreferences,
  private val mediaProvider: LissenMediaProvider,
  private val networkGenerationProvider: (() -> Long)? = null,
  private val onUpstreamNetworkError: ((Uri, Long?) -> Unit)? = null,
) : DataSource.Factory {
  private data class UpstreamConfig(
    val bypassSsl: Boolean,
    val clientCertAlias: String?,
    val requestHeaders: List<Pair<String, String>>,
  )

  private data class Factories(
    val config: UpstreamConfig,
    val default: CacheDataSource.Factory,
  )

  private val factoriesLock = Any()

  private var factories: Factories? = null

  private fun currentFactories(): Factories =
    synchronized(factoriesLock) {
      val rawHeaders = requestHeadersProvider.fetchRequestHeaders()
      val config =
        UpstreamConfig(
          bypassSsl = connection.getSslBypass(),
          clientCertAlias = connection.getClientCertAlias(),
          requestHeaders = rawHeaders.map { it.name to it.value },
        )

      factories
        ?.takeIf { it.config == config }
        ?.let { return it }

      return buildFactories(config, rawHeaders).also { factories = it }
    }

  private fun buildFactories(
    config: UpstreamConfig,
    rawHeaders: List<ServerRequestHeader>,
  ): Factories {
    val requestHeaders = config.requestHeaders.toMap()

    val upstreamFactory =
      OkHttpDataSource
        .Factory(
          createOkHttpClient(
            requestHeaders = rawHeaders,
            session = session,
            connection = connection,
            context = baseContext,
          ),
        ).setDefaultRequestProperties(requestHeaders)

    val defaultFactory =
      CacheDataSource
        .Factory()
        .setCache(mediaCache)
        .setUpstreamDataSourceFactory(DefaultDataSource.Factory(baseContext, upstreamFactory))
        .setCacheWriteDataSinkFactory(
          CacheDataSink
            .Factory()
            .setCache(mediaCache)
            .setFragmentSize(CacheDataSink.DEFAULT_FRAGMENT_SIZE),
        ).setFlags(
          CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR,
        )

    return Factories(config, defaultFactory)
  }

  override fun createDataSource(): DataSource =
    LocalFallbackDataSource(
      upstream = currentFactories().default.createDataSource(),
      local = FileDataSource(),
      mediaProvider = mediaProvider,
      cacheKeyProvider = { itemId, fileId -> stableCacheKey(session.getHost(), itemId, fileId) },
      networkGenerationProvider = networkGenerationProvider,
      onUpstreamNetworkError = onUpstreamNetworkError,
    )
}

fun stableCacheKey(
  externalHost: String?,
  itemId: String,
  fileId: String,
): String? {
  val canonical = canonicalizeExternalHost(externalHost) ?: return null
  return "lissen:${canonical.toFileKey().take(CACHE_KEY_HOST_HASH_LENGTH)}:$itemId:$fileId"
}

private fun canonicalizeExternalHost(externalHost: String?): String? {
  val trimmed = externalHost?.trim()?.takeIf { it.isNotEmpty() } ?: return null

  if (trimmed.contains("://")) {
    val parsed =
      runCatching { URI(trimmed) }
        .getOrNull()
        ?.takeIf { !it.scheme.isNullOrBlank() && !it.rawAuthority.isNullOrBlank() }

    if (parsed != null) {
      val scheme = parsed.scheme.lowercase(Locale.ROOT)
      val authority = parsed.rawAuthority.lowercase(Locale.ROOT)
      val path = (parsed.rawPath ?: "").trimEnd('/')
      return "$scheme://$authority$path"
    }

    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) return null
    val scheme = trimmed.substring(0, schemeEnd).lowercase(Locale.ROOT)
    val remainder = trimmed.substring(schemeEnd + 3)
    val slashIndex = remainder.indexOf('/')
    val authority =
      (if (slashIndex == -1) remainder else remainder.substring(0, slashIndex))
        .lowercase(Locale.ROOT)
        .takeIf { it.isNotEmpty() }
        ?: return null
    val path = if (slashIndex == -1) "" else remainder.substring(slashIndex).trimEnd('/')
    return "$scheme://$authority$path"
  }

  val withoutTrailingSlash = trimmed.trimEnd('/').takeIf { it.isNotEmpty() } ?: return null
  val slashIndex = withoutTrailingSlash.indexOf('/')
  return if (slashIndex == -1) {
    withoutTrailingSlash.lowercase(Locale.ROOT)
  } else {
    val authority = withoutTrailingSlash.substring(0, slashIndex).lowercase(Locale.ROOT)
    if (authority.isEmpty()) return null
    authority + withoutTrailingSlash.substring(slashIndex)
  }
}

@OptIn(UnstableApi::class)
internal fun isHttpResponseCodeError(error: Throwable): Boolean {
  var current: Throwable? = error
  var depth = 0
  while (current != null && depth < MAX_CAUSE_CHAIN_DEPTH) {
    if (current is HttpDataSource.InvalidResponseCodeException) {
      return true
    }
    current = current.cause
    depth++
  }
  return false
}

@OptIn(UnstableApi::class)
internal class LocalFallbackDataSource(
  private val upstream: DataSource,
  private val local: DataSource,
  private val mediaProvider: LissenMediaProvider,
  private val cacheKeyProvider: (String, String) -> String? = { _, _ -> null },
  private val networkGenerationProvider: (() -> Long)? = null,
  private val onUpstreamNetworkError: ((Uri, Long?) -> Unit)? = null,
) : DataSource by upstream {
  private var activeDataSource: DataSource = upstream

  private var resolvedItemId: String? = null
  private var resolvedFileId: String? = null
  private var resolvedSpec: DataSpec? = null
  private var resolvedNetworkGeneration: Long? = null
  private var bytesRead: Long = 0L
  private var lastLocalCheckBytes: Long = 0L
  private var usingLocal: Boolean = false

  override fun open(dataSpec: DataSpec): Long {
    resolvedNetworkGeneration = networkGenerationProvider?.invoke()
    val (itemId, fileId) = parseLissenUri(dataSpec.uri) ?: return openPassthrough(dataSpec)

    val resolvedUri =
      mediaProvider
        .provideFileUri(itemId, fileId)
        .fold(
          onSuccess = { it },
          onFailure = { dataSpec.uri },
        )

    Timber.d("Resolved Uri: $resolvedUri for itemId = $itemId and fileId = $fileId")

    usingLocal = resolvedUri.scheme == "file"
    val cacheKey =
      if (!usingLocal && (resolvedUri.scheme == "http" || resolvedUri.scheme == "https")) {
        cacheKeyProvider(itemId, fileId)
      } else {
        null
      }

    val spec =
      dataSpec
        .buildUpon()
        .setUri(resolvedUri)
        .setKey(cacheKey)
        .build()

    activeDataSource = if (usingLocal) local else upstream

    resolvedItemId = itemId
    resolvedFileId = fileId
    resolvedSpec = spec
    bytesRead = 0L
    lastLocalCheckBytes = 0L

    return try {
      activeDataSource.open(spec)
    } catch (networkError: IOException) {
      if (!usingLocal) {
        val localLength = switchToLocalWithLength()
        if (localLength != null) {
          return localLength
        }
        if (!isHttpResponseCodeError(networkError)) {
          onUpstreamNetworkError?.invoke(resolvedUri, resolvedNetworkGeneration)
        }
      }
      throw networkError
    }
  }

  override fun read(
    buffer: ByteArray,
    offset: Int,
    length: Int,
  ): Int =
    try {
      activeDataSource.read(buffer, offset, length).also { count ->
        if (count > 0) {
          bytesRead += count
          if (!usingLocal && bytesRead - lastLocalCheckBytes >= LOCAL_UPGRADE_CHECK_BYTES) {
            lastLocalCheckBytes = bytesRead
            val _ = switchToLocalIfAvailable()
          }
        }
      }
    } catch (networkError: IOException) {
      if (switchToLocalIfAvailable()) {
        activeDataSource.read(buffer, offset, length).also { if (it > 0) bytesRead += it }
      } else {
        if (!usingLocal && !isHttpResponseCodeError(networkError)) {
          resolvedSpec?.uri?.let { uri -> onUpstreamNetworkError?.invoke(uri, resolvedNetworkGeneration) }
        }
        throw networkError
      }
    }

  private fun openPassthrough(dataSpec: DataSpec): Long {
    usingLocal = false
    activeDataSource = upstream

    resolvedItemId = null
    resolvedFileId = null
    resolvedSpec = null
    resolvedNetworkGeneration = null
    bytesRead = 0L
    lastLocalCheckBytes = 0L

    return upstream.open(dataSpec)
  }

  private fun switchToLocalIfAvailable(): Boolean = switchToLocalWithLength() != null

  private fun switchToLocalWithLength(): Long? {
    if (usingLocal) return null

    val itemId = resolvedItemId ?: return null
    val fileId = resolvedFileId ?: return null
    val spec = resolvedSpec ?: return null
    if (spec.length != C.LENGTH_UNSET.toLong() && bytesRead >= spec.length) return null

    val localUri =
      mediaProvider
        .provideFileUri(itemId, fileId)
        .fold(onSuccess = { it }, onFailure = { null })
        ?.takeIf { it.scheme == "file" }
        ?: return null

    val resumeSpec =
      spec
        .subrange(bytesRead)
        .buildUpon()
        .setUri(localUri)
        .setKey(null)
        .build()

    return try {
      val openedLength = local.open(resumeSpec)
      val _ = runCatching { activeDataSource.close() }
      activeDataSource = local
      usingLocal = true

      Timber.d("Seamlessly switched to local file $localUri at offset ${spec.position + bytesRead}")
      openedLength
    } catch (localError: IOException) {
      val _ = runCatching { local.close() }
      Timber.w(localError, "Failed to fall back to local file for itemId = $itemId, fileId = $fileId")
      null
    }
  }

  override fun getUri() = activeDataSource.uri

  override fun close() {
    try {
      activeDataSource.close()
    } finally {
      resolvedNetworkGeneration = null
    }
  }

  internal companion object {
    const val LOCAL_UPGRADE_CHECK_BYTES = 512L * 1024L
  }
}
