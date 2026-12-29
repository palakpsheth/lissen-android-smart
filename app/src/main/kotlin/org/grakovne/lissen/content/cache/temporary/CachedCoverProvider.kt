package org.grakovne.lissen.content.cache.temporary

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.cache.common.ensureSrgb
import org.grakovne.lissen.content.cache.common.withBlur
import timber.log.Timber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CachedCoverProvider
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val properties: ShortTermCacheStorageProperties,
    private val pruner: CoverCachePruner,
  ) {
    private val locks = ConcurrentHashMap<String, Mutex>()

    suspend fun provideCover(
      channel: MediaChannel,
      itemId: String,
    ): OperationResult<File> = provide(itemId) { channel.fetchBookCover(itemId) }

    suspend fun provideAuthorCover(
      channel: MediaChannel,
      authorId: String,
      updatedAt: Long? = null,
    ): OperationResult<File> {
      val lock = locks.computeIfAbsent("author:$authorId") { Mutex() }
      return lock.withLock {
        val cached = fetchVersionedAuthorCover(authorId, updatedAt)
        if (cached != null) {
          Timber.d("Fetched cached author cover $authorId (updatedAt=$updatedAt)")
          return@withLock OperationResult.Success(cached)
        }

        when (val result = cacheCover(authorId) { channel.fetchAuthorCover(authorId) }) {
          is OperationResult.Success -> {
            if (updatedAt != null && updatedAt > 0L) {
              writeVersionStamp(authorId, updatedAt)
            }
            Timber.d("Caching author cover $authorId (updatedAt=$updatedAt)")
            result
          }

          is OperationResult.Error -> {
            if (result.code == OperationError.NotFoundError) {
              evictAuthorCover(authorId)
              result
            } else {
              fetchCachedCover(authorId)?.let { existing ->
                Timber.d("Preserved cached author cover $authorId on transient error ${result.code}")
                OperationResult.Success(existing)
              } ?: result
            }
          }
        }
      }
    }

    private suspend fun fetchVersionedAuthorCover(
      authorId: String,
      updatedAt: Long?,
    ): File? =
      withContext(Dispatchers.IO) {
        val dest = properties.provideCoverPath(authorId)
        if (!dest.exists()) return@withContext null
        if (updatedAt == null || updatedAt <= 0L) return@withContext dest

        val stampFile = versionStampFile(dest)
        val cachedVersion =
          if (stampFile.exists()) {
            runCatching { stampFile.readText().trim().toLongOrNull() }.getOrNull()
          } else {
            null
          }
        if (cachedVersion == null || updatedAt > cachedVersion) {
          return@withContext null
        }
        dest
      }

    private suspend fun evictAuthorCover(authorId: String) {
      withContext(Dispatchers.IO) {
        val dest = properties.provideCoverPath(authorId)
        dest.delete()
        versionStampFile(dest).delete()
      }
    }

    private suspend fun writeVersionStamp(
      authorId: String,
      updatedAt: Long,
    ) {
      withContext(Dispatchers.IO) {
        val dest = properties.provideCoverPath(authorId)
        val stampFile = versionStampFile(dest)
        stampFile.parentFile?.mkdirs()
        runCatching { stampFile.writeText(updatedAt.toString()) }
      }
    }

    private fun versionStampFile(dest: File): File = File(dest.parentFile, "${dest.name}.ver")

    private suspend fun provide(
      cacheKey: String,
      fetch: suspend () -> OperationResult<File>,
    ): OperationResult<File> {
      val lock = locks.computeIfAbsent(cacheKey) { Mutex() }
      return lock.withLock {
        when (val cover = fetchCachedCover(cacheKey)) {
          null -> cacheCover(cacheKey, fetch).also { Timber.d("Caching cover $cacheKey") }
          else -> OperationResult.Success(cover).also { Timber.d("Fetched cached $cacheKey") }
        }
      }
    }

    fun clearCache() =
      properties
        .provideCoverCacheFolder()
        .deleteRecursively()
        .also { Timber.d("Clear cover short-term cache") }

    private suspend fun fetchCachedCover(itemId: String): File? =
      withContext(Dispatchers.IO) {
        properties.provideCoverPath(itemId).takeIf { it.exists() }
      }

    private suspend fun cacheCover(
      cacheKey: String,
      fetch: suspend () -> OperationResult<File>,
    ): OperationResult<File> {
      val dest = properties.provideCoverPath(cacheKey)

      return withContext(Dispatchers.IO) {
        when (val result = fetch()) {
          is OperationResult.Success -> {
            val source = result.data
            val blurred = source.withBlur(context)
            dest.parentFile?.mkdirs()
            blurred.copyTo(dest, overwrite = true)
            if (blurred != source) blurred.delete()
            source.delete()
            val cached = dest.ensureSrgb()
            pruner.maybePrune(properties.provideCoverCacheFolder(), cached.length())
            OperationResult.Success(cached)
          }

          is OperationResult.Error -> {
            OperationResult.Error(result.code, result.message)
          }
        }
      }
    }
  }
