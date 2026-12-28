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
import java.util.concurrent.atomic.AtomicLong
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
              val parsedUrl = url.toHttpUrlOrNull() ?: continue
              if (ApiCachePolicy.isProgressUrl(parsedUrl)) {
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

@Singleton
class ProgressVersionTracker
  @Inject
  constructor() {
    private val committed = AtomicLong(0L)
    private val invalidatedEpoch = AtomicLong(0L)
    private val handledEpoch = AtomicLong(0L)

    fun invalidate() {
      invalidatedEpoch.incrementAndGet()
    }

    fun snapshot(): Snapshot {
      val currentCommitted = committed.get()
      val epoch = invalidatedEpoch.get()
      return Snapshot(
        committed = currentCommitted,
        epoch = epoch,
        isInvalidated = epoch > handledEpoch.get(),
      )
    }

    fun commit(
      candidate: Long,
      epoch: Long,
    ) {
      committed.accumulateAndGet(candidate, ::maxOf)
      handledEpoch.accumulateAndGet(epoch, ::maxOf)
    }

    fun reset() {
      committed.set(0L)
      handledEpoch.set(invalidatedEpoch.get())
    }

    data class Snapshot(
      val committed: Long,
      val epoch: Long,
      val isInvalidated: Boolean,
    )
  }
