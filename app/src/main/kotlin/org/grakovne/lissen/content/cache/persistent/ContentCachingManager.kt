package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.common.copyTo
import org.grakovne.lissen.content.cache.common.CHAPTER_FILE_OVERLAP_EPSILON
import org.grakovne.lissen.content.cache.common.findRelatedFiles
import org.grakovne.lissen.content.cache.common.withBlur
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.PlayingChapter
import timber.log.Timber
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

@Singleton
class ContentCachingManager
  @Inject
  constructor(
    @param:ApplicationContext private val context: Context,
    private val bookRepository: CachedBookRepository,
    private val libraryRepository: CachedLibraryRepository,
    private val properties: OfflineBookStorageProperties,
    private val registry: CachingSessionRegistry,
    private val progress: ContentCachingProgress,
  ) {
    fun cacheMediaItem(
      mediaItem: DetailedItem,
      option: DownloadOption,
      channel: MediaChannel,
      currentTotalPosition: Double,
    ) = flow {
      Timber.d("Caching media item ${mediaItem.id}: option=$option, position=${currentTotalPosition.toInt()}s")
      val context = coroutineContext

      val requestedChapters =
        calculateRequestedChapters(
          book = mediaItem,
          option = option,
          currentTotalPosition = currentTotalPosition,
        )

      // compare by id: the cached item is canonical, while the playing one may be reordered with different bounds
      val cachedBook = bookRepository.fetchBook(bookId = mediaItem.id)

      // probe only the chapters this request asks for: existence checks are disk I/O and the
      // collector may run on the main thread. The cached chapter owns the canonical bounds;
      // one probe per file, shared files are probed once.
      val requestedExistingChapterIds =
        withContext(Dispatchers.IO) {
          val cached = cachedBook ?: return@withContext emptySet<String>()
          val requestedIds = requestedChapters.mapTo(mutableSetOf()) { it.id }
          val fileExists = mutableMapOf<String, Boolean>()

          cached.chapters
            .filter { it.id in requestedIds && it.available }
            .filter { chapter ->
              findRelatedFiles(chapter, cached.files).all { file ->
                fileExists.getOrPut(file.id) { properties.provideMediaCachePatch(mediaItem.id, file.id).exists() }
              }
            }.map { it.id }
            .toSet()
        }

      val cachingChapters = requestedChapters.filterNot { it.id in requestedExistingChapterIds }

      val requestedFiles = findRequestedFiles(mediaItem, cachingChapters, CHAPTER_FILE_OVERLAP_EPSILON)

      if (requestedFiles.isEmpty()) {
        emit(CacheState(CacheStatus.Completed))
        return@flow
      }

      emit(CacheState(CacheStatus.Caching))

      val mediaCachingResult =
        cacheBookMedia(
          mediaItem.id,
          requestedFiles,
          channel,
        ) { withContext(context) { emit(CacheState(CacheStatus.Caching, it)) } }

      // cover, author images and libraries are incidental: their failure must not wipe downloaded audio
      cacheBookCover(mediaItem, channel)
      cacheAuthorImages(mediaItem, channel)
      cacheLibraries(channel)

      if (mediaCachingResult.status == CacheStatus.Completed) {
        cacheBookInfo(mediaItem, requestedChapters)
        emit(CacheState(CacheStatus.Completed))
      } else {
        // keep files a cached chapter still needs; never write a zero-chapter book row
        val existingChapterIds =
          withContext(Dispatchers.IO) {
            val cached = cachedBook ?: return@withContext emptySet<String>()

            cached.chapters
              .filter { it.available }
              .filter { chapter ->
                findRelatedFiles(chapter, cached.files).all { file ->
                  properties.provideMediaCachePatch(mediaItem.id, file.id).exists()
                }
              }.map { it.id }
              .toSet()
          }

        val protectedFileIds =
          findRequestedFiles(
            mediaItem,
            mediaItem.chapters.filter { it.id in existingChapterIds },
          ).mapTo(mutableSetOf()) { it.id }

        // resumed files are progress too: a later failure must not delete files an earlier attempt already wrote
        requestedFiles
          .filter { properties.provideMediaCachePatch(mediaItem.id, it.id).exists() }
          .mapTo(protectedFileIds) { it.id }

        deleteChapterFiles(mediaItem, cachingChapters, protectedFileIds, CHAPTER_FILE_OVERLAP_EPSILON)
        emit(CacheState(CacheStatus.Error))
      }
    }

    suspend fun dropCache(
      item: DetailedItem,
      chapter: PlayingChapter,
    ) {
      Timber.d("Dropping cache for ${item.id}, chapter=${chapter.id}")

      val cachedBook = bookRepository.fetchBook(item.id)

      // a file shared with a remaining cached chapter must survive the drop
      val remainingCachedChapters =
        cachedBook
          ?.chapters
          ?.filter { it.available && it.id != chapter.id }
          .orEmpty()

      val protectedFileIds =
        findRequestedFiles(cachedBook ?: item, remainingCachedChapters).mapTo(mutableSetOf()) { it.id }

      bookRepository
        .cacheBook(
          book = item,
          fetchedChapters = emptyList(),
          droppedChapters = listOf(chapter),
        )

      deleteChapterFiles(item, listOf(chapter), protectedFileIds)
    }

    private suspend fun deleteChapterFiles(
      item: DetailedItem,
      chapters: List<PlayingChapter>,
      skipFileIds: Set<String> = emptySet(),
      minOverlap: Double = 0.0,
    ) {
      findRequestedFiles(item, chapters, minOverlap)
        .filterNot { it.id in skipFileIds }
        .forEach { file ->
          val binaryContent = properties.provideMediaCachePatch(item.id, file.id)

          if (binaryContent.exists()) {
            binaryContent.delete()
          }
        }
    }

    suspend fun dropCache(itemId: String) {
      Timber.d("Dropping full cache for $itemId")
      bookRepository.removeBook(itemId)

      val cachedContent: File = properties.provideBookCache(itemId)

      if (cachedContent.exists()) {
        cachedContent.deleteRecursively()
      }
    }

    suspend fun dropAllCache() {
      Timber.d("Dropping all cache")

      registry
        .cancelAll()
        .forEach { progress.emit(it, CacheState(CacheStatus.Idle)) }

      bookRepository.dropCache()

      withContext(Dispatchers.IO) {
        val storage = properties.provideActiveStorage()

        if (storage.exists() && storage.deleteRecursively().not()) {
          Timber.e("Unable to fully remove media cache at $storage")
        }
      }
    }

    fun hasMetadataCached(mediaItemId: String) = bookRepository.provideCacheState(mediaItemId)

    fun hasMetadataCached(
      mediaItemId: String,
      chapterId: String,
    ) = bookRepository.provideCacheState(mediaItemId, chapterId)

    fun provideCachedChapterIds(mediaItemId: String) = bookRepository.provideCachedChapterIds(mediaItemId)

    private suspend fun cacheBookMedia(
      bookId: String,
      files: List<BookFile>,
      channel: MediaChannel,
      onProgress: suspend (Double) -> Unit,
    ): CacheState =
      withContext(Dispatchers.IO) {
        val client =
          channel.provideDownloadClient()
            ?: run {
              Timber.e("Unable to cache media content for $bookId: no download client available")
              return@withContext CacheState(CacheStatus.Error)
            }

        val pendingFiles = files.filterNot { properties.provideMediaCachePatch(bookId, it.id).exists() }

        // a killed process leaves <name>.tmp files behind; only stale ones are removed, so a live
        // writer's fresh temp file is never deleted by a replacement download
        val orphanCutoff = System.currentTimeMillis() - TEMP_FILE_MAX_AGE_MS
        files
          .mapNotNull { properties.provideMediaCachePatch(bookId, it.id).parentFile }
          .distinct()
          .forEach { dir ->
            dir
              .listFiles { f -> f.isFile && f.name.endsWith(TEMP_FILE_SUFFIX) && f.lastModified() < orphanCutoff }
              ?.forEach { it.delete() }
          }

        if (pendingFiles.isEmpty()) return@withContext CacheState(CacheStatus.Completed)

        // resumed files are progress too: the fraction must span every requested file, not only the pending ones
        val skippedFileSize = files.filterNot { it in pendingFiles }.mapNotNull { it.size }.sum()
        val totalFileSize = skippedFileSize + pendingFiles.mapNotNull { it.size }.sum()
        val reportingSizeThreshold = totalFileSize / 100.0
        var fetchedFileSize = skippedFileSize.toDouble()

        if (totalFileSize > 0 && fetchedFileSize > 0) {
          onProgress(fetchedFileSize / totalFileSize.toDouble())
        }

        pendingFiles.forEach { file ->
          val uri = channel.provideFileUri(bookId, file.id)
          val request = Request.Builder().url(uri.toString()).build()
          val response =
            try {
              client.newCall(request).execute()
            } catch (ex: IOException) {
              Timber.e("Unable to cache media content for $bookId due to: ${ex.message}")
              return@withContext CacheState(CacheStatus.Error)
            }

          if (!response.isSuccessful) {
            Timber.e("Unable to cache media content: $response")
            response.close()
            return@withContext CacheState(CacheStatus.Error)
          }

          val body = response.body
          val dest = properties.provideMediaCachePatch(bookId, file.id)
          dest.parentFile?.mkdirs()
          val tempDest =
            try {
              cacheTempFile(dest)
            } catch (ex: Exception) {
              Timber.e(ex, "Unable to prepare a temp file for ${file.id} in $bookId")
              response.close()
              return@withContext CacheState(CacheStatus.Error)
            }

          try {
            tempDest.outputStream().use { output ->
              body.byteStream().use { input ->
                var lastReportedSize = 0.0
                input.copyTo(output) {
                  fetchedFileSize += it

                  if (totalFileSize > 0 && fetchedFileSize - lastReportedSize >= reportingSizeThreshold) {
                    lastReportedSize = fetchedFileSize
                    onProgress(fetchedFileSize / totalFileSize.toDouble())
                  }
                }
              }
            }
            if (!tempDest.renameTo(dest)) {
              return@withContext CacheState(CacheStatus.Error)
            }
          } catch (ex: Exception) {
            Timber.e("Unable to cache media file ${file.id} for $bookId due to: ${ex.message}")
            return@withContext CacheState(CacheStatus.Error)
          } finally {
            tempDest.delete()
          }
        }

        CacheState(CacheStatus.Completed)
      }

    private suspend fun cacheBookCover(
      book: DetailedItem,
      channel: MediaChannel,
    ): CacheState {
      val file = properties.provideBookCoverPath(book.id)

      return withContext(Dispatchers.IO) {
        channel
          .fetchBookCover(book.id)
          .fold(
            onSuccess = { cover ->
              try {
                val blurred = cover.withBlur(context)
                blurred.copyTo(file, overwrite = true)
                if (blurred != cover) blurred.delete()
                cover.delete()
              } catch (ex: Exception) {
                Timber.e("Unable to cache cover for ${book.id} due to: ${ex.message}")
              }
              CacheState(CacheStatus.Completed)
            },
            onFailure = {
              CacheState(CacheStatus.Completed)
            },
          )
      }
    }

    private suspend fun cacheAuthorImages(
      book: DetailedItem,
      channel: MediaChannel,
    ): CacheState =
      withContext(Dispatchers.IO) {
        book.authors.forEach { author ->
          channel
            .fetchAuthorCover(author.id)
            .fold(
              onSuccess = { image ->
                try {
                  val dest = properties.provideAuthorImagePath(author.name)
                  dest.parentFile?.mkdirs()
                  val blurred = image.withBlur(context)
                  blurred.copyTo(dest, overwrite = true)
                  if (blurred != image) blurred.delete()
                  image.delete()
                } catch (ex: Exception) {
                  Timber.e("Unable to cache author image for ${author.name} due to: ${ex.message}")
                }
              },
              onFailure = {
              },
            )
        }

        CacheState(CacheStatus.Completed)
      }

    private suspend fun cacheBookInfo(
      book: DetailedItem,
      fetchedChapters: List<PlayingChapter>,
    ): CacheState =
      bookRepository
        .cacheBook(book, fetchedChapters, emptyList())
        .let { CacheState(CacheStatus.Completed) }

    private suspend fun cacheLibraries(channel: MediaChannel): CacheState =
      channel
        .fetchLibraries()
        .foldAsync(
          onSuccess = {
            libraryRepository.cacheLibraries(it)
            CacheState(CacheStatus.Completed)
          },
          onFailure = {
            Timber.w("Unable to refresh libraries during caching: ${it.code}")
            CacheState(CacheStatus.Error)
          },
        )

    private fun findRequestedFiles(
      book: DetailedItem,
      requestedChapters: List<PlayingChapter>,
      minOverlap: Double = 0.0,
    ): List<BookFile> =
      requestedChapters
        .flatMap { findRelatedFiles(it, book.files, minOverlap) }
        .distinctBy { it.id }
  }

internal fun cacheTempFile(dest: File): File = File.createTempFile(dest.name, TEMP_FILE_SUFFIX, dest.parentFile)

internal const val TEMP_FILE_SUFFIX = ".tmp"
private const val TEMP_FILE_MAX_AGE_MS = 60L * 60L * 1000L
