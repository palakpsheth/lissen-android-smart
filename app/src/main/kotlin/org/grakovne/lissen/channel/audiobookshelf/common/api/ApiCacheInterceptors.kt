package org.grakovne.lissen.channel.audiobookshelf.common.api

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

object ApiCachePolicy {
  const val METADATA_TTL_SECONDS = 3_600
  const val PROGRESS_TTL_SECONDS = 60

  fun isProgressPath(path: String): Boolean {
    val normalized = path.trimEnd('/').ifEmpty { "/" }
    return normalized.endsWith("/api/me") ||
      normalized.contains("/api/me/progress/") ||
      normalized.endsWith("/personalized")
  }

  fun isProgressUrl(url: HttpUrl): Boolean =
    isProgressPath(url.encodedPath) ||
      url.queryParameterValues("filter").any { it?.startsWith("progress.") == true }

  fun ttlSeconds(path: String): Int =
    if (isProgressPath(path)) {
      PROGRESS_TTL_SECONDS
    } else {
      METADATA_TTL_SECONDS
    }

  fun ttlSeconds(url: HttpUrl): Int =
    if (isProgressUrl(url)) {
      PROGRESS_TTL_SECONDS
    } else {
      METADATA_TTL_SECONDS
    }
}

class ResponseCacheInterceptor : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val response = chain.proceed(request)

    if (request.method != "GET" || request.tag(Cacheable::class.java) == null) {
      return response
    }

    if (!response.isSuccessful || response.headers["Cache-Control"] != null) {
      return response
    }

    val contentType = response.header("Content-Type") ?: return response
    if (!contentType.contains("json", ignoreCase = true)) {
      return response
    }

    val ttl = ApiCachePolicy.ttlSeconds(request.url)
    return response
      .newBuilder()
      .header("Cache-Control", "private, max-age=$ttl")
      .build()
  }
}

class OfflineFallbackInterceptor(
  private val networkAvailable: () -> Boolean,
  private val hasAlternateHost: () -> Boolean = { false },
) : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    if (
      request.method != "GET" ||
      request.tag(Cacheable::class.java) == null ||
      request.headers["Cache-Control"]?.contains("no-store", ignoreCase = true) == true
    ) {
      return chain.proceed(request)
    }

    if (!networkAvailable()) {
      val offlineRequest =
        request
          .newBuilder()
          .header("Cache-Control", ONLY_IF_CACHED_HEADER)
          .build()
      val response = chain.proceed(offlineRequest)
      if (response.code == HTTP_GATEWAY_TIMEOUT) {
        response.close()
        throw IOException("Offline cache miss for ${request.url.encodedPath}")
      }
      return response
    }

    return try {
      chain.proceed(request)
    } catch (e: IOException) {
      if (chain.call().isCanceled() || hasAlternateHost()) {
        throw e
      }
      val fallbackRequest =
        request
          .newBuilder()
          .header("Cache-Control", ONLY_IF_CACHED_HEADER)
          .build()
      val cached = chain.proceed(fallbackRequest)
      if (cached.code == HTTP_GATEWAY_TIMEOUT) {
        cached.close()
        throw e
      }
      cached
    }
  }

  private companion object {
    const val HTTP_GATEWAY_TIMEOUT = 504
    const val ONLY_IF_CACHED_HEADER = "only-if-cached, max-stale=31536000"
  }
}

class RefreshInterceptor(
  private val refreshScope: RefreshScope,
) : Interceptor {
  override fun intercept(chain: Interceptor.Chain): Response {
    val request = chain.request()
    val shouldRevalidate =
      refreshScope.isActive &&
        request.method == "GET" &&
        request.tag(Cacheable::class.java) != null &&
        request.headers["Cache-Control"] == null

    if (!shouldRevalidate) {
      return chain.proceed(request)
    }

    return chain.proceed(
      request
        .newBuilder()
        .header("Cache-Control", "max-age=0")
        .build(),
    )
  }
}
