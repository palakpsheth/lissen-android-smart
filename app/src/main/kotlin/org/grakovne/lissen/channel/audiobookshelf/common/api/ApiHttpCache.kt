package org.grakovne.lissen.channel.audiobookshelf.common.api

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ApiHttpCache
  internal constructor(
    val cache: Cache,
  ) {
    @Inject
    constructor(
      @ApplicationContext context: Context,
    ) : this(Cache(File(context.cacheDir, CACHE_DIR), MAX_SIZE_BYTES))

    private val mutex = Mutex()

    suspend fun evictAll() {
      withContext(Dispatchers.IO) {
        mutex.withLock {
          runCatching {
            cache.evictAll()
          }.onFailure { error ->
            Timber.w("Failed to evict HTTP cache: ${error.message}")
          }
        }
      }
    }

    suspend fun evictProgressPaths(): Int =
      withContext(Dispatchers.IO) {
        mutex.withLock {
          runCatching {
            var removed = 0
            val iterator = cache.urls()
            while (iterator.hasNext()) {
              val url = iterator.next()
              val path = url.toHttpUrlOrNull()?.encodedPath ?: continue
              if (ApiCachePolicy.isProgressPath(path)) {
                iterator.remove()
                removed++
              }
            }
            removed
          }.getOrElse { error ->
            Timber.w("Failed to evict progress paths from HTTP cache: ${error.message}")
            0
          }
        }
      }

    companion object {
      const val CACHE_DIR = "http_cache"
      const val MAX_SIZE_BYTES = 64L * 1024 * 1024
    }
  }

@Singleton
class RefreshScope
  @Inject
  constructor() {
    private val activeCount = AtomicInteger(0)

    val isActive: Boolean
      get() = activeCount.get() > 0

    suspend fun <T> revalidating(block: suspend () -> T): T {
      activeCount.incrementAndGet()
      return try {
        block()
      } finally {
        activeCount.decrementAndGet()
      }
    }
  }
