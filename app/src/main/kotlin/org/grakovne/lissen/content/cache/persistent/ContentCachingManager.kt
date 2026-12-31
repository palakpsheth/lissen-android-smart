package org.grakovne.lissen.content.cache.persistent

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Request
import org.grakovne.lissen.R
import org.grakovne.lissen.channel.common.MediaChannel
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.OperationResult
import org.grakovne.lissen.content.cache.common.CHAPTER_FILE_OVERLAP_EPSILON
import org.grakovne.lissen.content.cache.common.FileTimeline
import org.grakovne.lissen.content.cache.common.buildFileTimeline
import org.grakovne.lissen.content.cache.common.ensureSrgb
import org.grakovne.lissen.content.cache.common.findRelatedFiles
import org.grakovne.lissen.content.cache.common.reconcilingLocalFiles
import org.grakovne.lissen.content.cache.common.withBlur
import org.grakovne.lissen.content.cache.persistent.api.CachedBookRepository
import org.grakovne.lissen.content.cache.persistent.api.CachedLibraryRepository
import org.grakovne.lissen.domain.BookFile
import org.grakovne.lissen.domain.BookPlaylist
import org.grakovne.lissen.domain.CacheStatus
import org.grakovne.lissen.domain.DetailedItem
import org.grakovne.lissen.domain.DownloadOption
import org.grakovne.lissen.domain.PlayingChapter
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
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
    private val storageSpaceProvider: StorageSpaceProvider,
  ) {
    internal var retryDelay: suspend (Long) -> Unit = { delay(it) }
    internal var nowMillis: () -> Long = System::currentTimeMillis
    private val retryPolicy = DownloadRetryPolicy()
    private val cacheStateMutex = Mutex()

    fun cacheMediaItem(
      mediaItem: DetailedItem,
      option: DownloadOption,
      channel: MediaChannel,
      currentTotalPosition: Double,
      isPaused: () -> Boolean = { registry.isPaused(mediaItem.id) },
      onCall: (Call) -> Unit = {},
    ): Flow<CacheState> =
      flow {
        Timber.d("Caching media item ${mediaItem.id}: option=$option, position=${currentTotalPosition.toInt()}s")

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
          cachedBook?.let { cached ->
            val requestedIds = requestedChapters.mapTo(mutableSetOf()) { it.id }
            val cachedTimeline = buildFileTimeline(cached.files)
            val fileExists = mutableMapOf<String, Boolean>()

            cached.chapters
              .filter { it.id in requestedIds }
              .groupBy { it.id }
              .filterValues { entries ->
                entries.all { chapter ->
                  if (!chapter.available) return@all false
                  val related = relatedWithFallback(chapter, cachedTimeline)
                  related.isNotEmpty() &&
                    related.all { file ->
                      fileExists.getOrPut(file.id) {
                        isCachedFileValid(properties.provideMediaCachePatch(mediaItem.id, file.id))
                      }
                    }
                }
              }.keys
          } ?: emptySet()

        val cachingChapters = requestedChapters.filterNot { it.id in requestedExistingChapterIds }

        val mediaTimeline = buildFileTimeline(mediaItem.files)
        val requestedFiles =
          cachingChapters
            .flatMap { relatedWithFallback(it, mediaTimeline) }
            .distinctBy { it.id }

        if (requestedFiles.isEmpty()) {
          emit(CacheState(CacheStatus.Completed))
          return@flow
        }

        emit(CacheState(CacheStatus.Caching))

        val mediaCachingResult =
          try {
            cacheBookMedia(
              bookId = mediaItem.id,
              files = requestedFiles,
              channel = channel,
              isPaused = isPaused,
              onCall = onCall,
            ) { state ->
              emit(state)
            }
          } catch (paused: DownloadPausedException) {
            emit(paused.state)
            return@flow
          } catch (cancelled: CancellationException) {
            throw cancelled
          }

        if (mediaCachingResult.status == CacheStatus.Completed) {
          // cover, author images and libraries are incidental: their failure must not wipe downloaded audio
          cacheBookCover(mediaItem, channel)
          cacheAuthorImages(mediaItem, channel)
          cacheLibraries(channel)
          cacheBookInfo(mediaItem, channel, requestedChapters)
          emit(CacheState(CacheStatus.Completed))
        } else {
          // keep files a cached chapter still needs; never write a zero-chapter book row
          val existingChapterIds =
            cachedBook?.let { cached ->
              val cachedTimeline = buildFileTimeline(cached.files)
              cached.chapters
                .groupBy { it.id }
                .filterValues { entries ->
                  entries.all { chapter ->
                    if (!chapter.available) return@all false
                    val related = relatedWithFallback(chapter, cachedTimeline)
                    related.isNotEmpty() &&
                      related.all { file ->
                        isCachedFileValid(properties.provideMediaCachePatch(mediaItem.id, file.id))
                      }
                  }
                }.keys
            } ?: emptySet()

          val protectedFileIds =
            findRequestedFiles(
              mediaItem,
              mediaItem.chapters.filter { it.id in existingChapterIds },
            ).mapTo(mutableSetOf()) { it.id }

          // resumed files are progress too: a later failure must not delete files an earlier attempt already wrote
          requestedFiles
            .filter { isCachedFileValid(properties.provideMediaCachePatch(mediaItem.id, it.id)) }
            .mapTo(protectedFileIds) { it.id }

          deleteChapterFiles(mediaItem, cachingChapters, protectedFileIds, CHAPTER_FILE_OVERLAP_EPSILON)
          emit(
            CacheState(
              status = CacheStatus.Error,
              message = mediaCachingResult.message,
              outOfSpace = mediaCachingResult.outOfSpace,
            ),
          )
        }
      }.flowOn(Dispatchers.IO)

    fun partialFiles(bookId: String): List<File> {
      val bookDir = properties.provideBookCache(bookId)
      if (!bookDir.exists()) return emptyList()
      return bookDir
        .walkTopDown()
        .filter { it.isFile && it.name.endsWith(PARTIAL_SUFFIX) }
        .toList()
    }

    fun removePartialFiles(bookId: String) {
      partialFiles(bookId).forEach { it.delete() }
    }

    fun removeAllPartialFiles() {
      val root = properties.provideActiveStorage()
      if (!root.exists()) return
      root
        .walkTopDown()
        .filter { it.isFile && it.name.endsWith(PARTIAL_SUFFIX) }
        .forEach { it.delete() }
    }

    suspend fun dropCache(
      item: DetailedItem,
      chapter: PlayingChapter,
    ) {
      Timber.d("Dropping cache for ${item.id}, chapter=${chapter.id}")

      cacheStateMutex.withLock {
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
      cacheStateMutex.withLock {
        bookRepository.removeBook(itemId)

        val cachedContent: File = properties.provideBookCache(itemId)

        if (cachedContent.exists()) {
          cachedContent.deleteRecursively()
        }
      }
    }

    suspend fun dropAllCache() {
      Timber.d("Dropping all cache")

      cacheStateMutex.withLock {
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
    }

    fun hasMetadataCached(mediaItemId: String) = bookRepository.provideCacheState(mediaItemId)

    fun hasMetadataCached(
      mediaItemId: String,
      chapterId: String,
    ) = bookRepository.provideCacheState(mediaItemId, chapterId)

    fun provideCachedChapterIds(mediaItemId: String) = bookRepository.provideCachedChapterIds(mediaItemId)

    suspend fun isRequestedContentCached(
      mediaItem: DetailedItem,
      option: DownloadOption,
      currentTotalPosition: Double,
    ): Boolean =
      withContext(Dispatchers.IO) {
        cacheStateMutex.withLock {
          val requestedChapters =
            calculateRequestedChapters(
              book = mediaItem,
              option = option,
              currentTotalPosition = currentTotalPosition,
            )
          if (requestedChapters.isEmpty()) return@withLock true

          val cachedBook = bookRepository.fetchBook(bookId = mediaItem.id) ?: return@withLock false
          val cachedById = cachedBook.chapters.groupBy { it.id }
          val cachedTimeline = buildFileTimeline(cachedBook.files)
          val mediaTimeline = buildFileTimeline(mediaItem.files)
          val fileExists = mutableMapOf<String, Boolean>()

          fun isFileOnDisk(fileId: String): Boolean =
            fileExists.getOrPut(fileId) {
              isCachedFileValid(properties.provideMediaCachePatch(mediaItem.id, fileId))
            }

          val unmarkedChapterIds = mutableListOf<String>()

          for (chapter in requestedChapters) {
            val matchingCached = cachedById[chapter.id] ?: return@withLock false
            val mediaFiles = relatedWithFallback(chapter, mediaTimeline)

            for (cachedChapter in matchingCached) {
              val cachedFiles = relatedWithFallback(cachedChapter, cachedTimeline)
              when {
                cachedFiles.isEmpty() && mediaFiles.isEmpty() -> {
                  if (!(chapter.duration <= 0.0) || !cachedChapter.available) {
                    return@withLock false
                  }
                }

                cachedFiles.isEmpty() || mediaFiles.isEmpty() -> {
                  return@withLock false
                }

                !cachedFiles.all { isFileOnDisk(it.id) } || !mediaFiles.all { isFileOnDisk(it.id) } -> {
                  return@withLock false
                }

                !cachedChapter.available -> {
                  unmarkedChapterIds += cachedChapter.id
                }
              }
            }
          }

          if (unmarkedChapterIds.isNotEmpty()) {
            bookRepository.markChaptersCached(mediaItem.id, unmarkedChapterIds)
          }

          true
        }
      }

    private suspend fun cacheBookMedia(
      bookId: String,
      files: List<BookFile>,
      channel: MediaChannel,
      isPaused: () -> Boolean,
      onCall: (Call) -> Unit,
      onProgress: suspend (CacheState) -> Unit,
    ): CacheState {
      val baseClient =
        channel.provideDownloadClient()
          ?: run {
            Timber.e("Unable to cache media content for $bookId: no download client available")
            return CacheState(CacheStatus.Error, message = "Download client unavailable")
          }

      val client =
        baseClient
          .newBuilder()
          .cache(null)
          .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
          .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
          .build()

      val destinations = files.associate { it.id to properties.provideMediaCachePatch(bookId, it.id) }
      val pendingFiles = files.filterNot { isCachedFileValid(destinations.getValue(it.id)) }

      // a killed process leaves <name>.tmp files behind; only stale ones are removed, so a live
      // writer's fresh temp file is never deleted by a replacement download
      val orphanCutoff = nowMillis() - TEMP_FILE_MAX_AGE_MS
      destinations
        .values
        .mapNotNull { it.parentFile }
        .distinct()
        .forEach { dir ->
          dir
            .listFiles { f -> f.isFile && f.name.endsWith(TEMP_FILE_SUFFIX) && f.lastModified() < orphanCutoff }
            ?.forEach { it.delete() }
        }

      if (pendingFiles.isEmpty()) return CacheState(CacheStatus.Completed)

      val allSizesKnown = files.isNotEmpty() && files.all { (it.size ?: 0L) > 0L }
      val skippedFiles = files.filterNot { it in pendingFiles }
      val skippedFileSize = if (allSizesKnown) skippedFiles.sumOf { it.size ?: 0L } else 0L
      val totalFileSize = if (allSizesKnown) files.sumOf { it.size ?: 0L } else 0L

      val initialPartialBytes =
        if (allSizesKnown) {
          pendingFiles.sumOf { file ->
            partialFile(destinations.getValue(file.id)).takeIf { it.exists() }?.length()?.coerceAtLeast(0L) ?: 0L
          }
        } else {
          0L
        }

      fun buildPausedState(
        bytesDone: Long,
        completedFiles: Int,
      ): CacheState {
        val fraction =
          when {
            allSizesKnown && totalFileSize > 0L -> (bytesDone.toDouble() / totalFileSize.toDouble()).coerceIn(0.0, 1.0)
            files.isNotEmpty() -> ((skippedFiles.size + completedFiles).toDouble() / files.size.toDouble()).coerceIn(0.0, 1.0)
            else -> 0.0
          }
        return CacheState(
          status = CacheStatus.Paused,
          progress = fraction,
          bytesDone = if (allSizesKnown) bytesDone else 0L,
          bytesTotal = if (allSizesKnown) totalFileSize else 0L,
        )
      }

      if (isPaused()) {
        throw DownloadPausedException(buildPausedState(skippedFileSize + initialPartialBytes, 0))
      }

      val requiredBytes =
        pendingFiles.sumOf { file ->
          val partLen = partialFile(destinations.getValue(file.id)).takeIf { it.exists() }?.length()?.coerceAtLeast(0L) ?: 0L
          ((file.size ?: 0L) - partLen).coerceAtLeast(0L)
        } + FREE_SPACE_HEADROOM_BYTES

      val availableBytes = storageSpaceProvider.availableBytes()
      if (availableBytes < requiredBytes) {
        Timber.w("Insufficient storage for $bookId: available=$availableBytes, required=$requiredBytes")
        return CacheState(CacheStatus.Error, message = outOfSpaceMessage(), outOfSpace = true)
      }

      val speedMeter = DownloadSpeedMeter()
      var completedPendingBytes = 0L
      var completedPendingCount = 0
      var lastEmitMillis = 0L
      var lastSpeedSampleMillis = 0L
      var lastEmittedBytesDone = -1L

      if (allSizesKnown && totalFileSize > 0L && skippedFileSize > 0L) {
        val fraction = (skippedFileSize.toDouble() / totalFileSize.toDouble()).coerceIn(0.0, 1.0)
        lastEmittedBytesDone = skippedFileSize
        onProgress(
          CacheState(
            status = CacheStatus.Caching,
            progress = fraction,
            bytesDone = skippedFileSize,
            bytesTotal = totalFileSize,
          ),
        )
      }

      for (file in pendingFiles) {
        coroutineContext.ensureActive()
        val dest = destinations.getValue(file.id)
        val part = partialFile(dest)

        val parent = dest.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
          Timber.e("Unable to create cache directory for ${file.id} in $bookId")
          return CacheState(CacheStatus.Error, message = "Unable to create cache directory")
        }

        var retryIndex = 0
        var restartedRangeOnce = false
        var refreshedAuthOnce = false

        while (true) {
          coroutineContext.ensureActive()
          val prePartLen = part.takeIf { it.exists() }?.length()?.coerceAtLeast(0L) ?: 0L
          if (isPaused()) {
            throw DownloadPausedException(
              buildPausedState(skippedFileSize + completedPendingBytes + prePartLen, completedPendingCount),
            )
          }

          val expectedFileSize = file.size?.takeIf { it > 0L }
          var existingOffset = prePartLen
          if (expectedFileSize != null && existingOffset > expectedFileSize) {
            part.delete()
            existingOffset = 0L
          }

          var currentFileBytes = existingOffset
          if (expectedFileSize == null || existingOffset < expectedFileSize) {
            val uri = channel.provideFileUri(bookId, file.id)
            val requestBuilder = Request.Builder().url(uri.toString())
            if (existingOffset > 0L) {
              requestBuilder.header("Range", "bytes=$existingOffset-")
            }

            val call = client.newCall(requestBuilder.build())
            onCall(call)
            val cancelHandle =
              coroutineContext.job.invokeOnCompletion { cause ->
                if (cause != null) {
                  call.cancel()
                }
              }

            try {
              if (isPaused()) {
                call.cancel()
                throw DownloadPausedException(
                  buildPausedState(skippedFileSize + completedPendingBytes + currentFileBytes, completedPendingCount),
                )
              }

              val response = call.execute()
              if (!coroutineContext.isActive) {
                response.close()
                throw CancellationException("Download cancelled")
              }

              val code = response.code
              when {
                code == 416 -> {
                  response.close()
                  part.delete()
                  if (!restartedRangeOnce && existingOffset > 0L) {
                    restartedRangeOnce = true
                    continue
                  }
                  return CacheState(CacheStatus.Error, message = httpErrorMessage(code))
                }

                code == 401 || code == 403 -> {
                  response.close()
                  if (!refreshedAuthOnce) {
                    refreshedAuthOnce = true
                    val refreshed = channel.refreshAccessToken()
                    if (refreshed is OperationResult.Success && refreshed.data) {
                      continue
                    }
                  }
                  return CacheState(CacheStatus.Error, message = httpErrorMessage(code))
                }

                code == 206 -> {
                  val contentRange = response.header("Content-Range")
                  if (!isValidContentRange(contentRange, existingOffset, expectedFileSize)) {
                    response.close()
                    part.delete()
                    if (!restartedRangeOnce) {
                      restartedRangeOnce = true
                      continue
                    }
                    return CacheState(CacheStatus.Error, message = "Invalid Content-Range")
                  }
                  val contentRangeTotal = parseContentRangeTotal(contentRange)
                  val responseContentLength = declaredResponseBodyLength(response)?.let { existingOffset + it }
                  val streamError =
                    streamResponseToFile(
                      responseBodyStream = response.body.byteStream(),
                      part = part,
                      append = existingOffset > 0L,
                      onChunk = { chunk ->
                        coroutineContext.ensureActive()
                        if (isPaused()) {
                          throw DownloadPausedException(
                            buildPausedState(skippedFileSize + completedPendingBytes + currentFileBytes, completedPendingCount),
                          )
                        }
                        currentFileBytes += chunk
                        if (allSizesKnown && totalFileSize > 0L) {
                          val now = nowMillis()
                          val totalDone = skippedFileSize + completedPendingBytes + currentFileBytes
                          if (lastSpeedSampleMillis == 0L || now - lastSpeedSampleMillis >= SPEED_SAMPLE_INTERVAL_MS) {
                            lastSpeedSampleMillis = now
                            speedMeter.onBytes(now, totalDone)
                          }
                          if (lastEmitMillis == 0L || now - lastEmitMillis >= PROGRESS_EMIT_INTERVAL_MS) {
                            lastEmitMillis = now
                            lastEmittedBytesDone = totalDone
                            speedMeter.onBytes(now, totalDone)
                            onProgress(buildByteProgressState(totalDone, totalFileSize, speedMeter))
                          }
                        }
                      },
                      onClose = { response.close() },
                    )
                  if (streamError != null) return streamError
                  verifyPartLength(part, contentRangeTotal ?: responseContentLength ?: expectedFileSize)
                }

                code == 200 -> {
                  currentFileBytes = 0L
                  val responseContentLength = declaredResponseBodyLength(response)
                  val streamError =
                    streamResponseToFile(
                      responseBodyStream = response.body.byteStream(),
                      part = part,
                      append = false,
                      onChunk = { chunk ->
                        coroutineContext.ensureActive()
                        if (isPaused()) {
                          throw DownloadPausedException(
                            buildPausedState(skippedFileSize + completedPendingBytes + currentFileBytes, completedPendingCount),
                          )
                        }
                        currentFileBytes += chunk
                        if (allSizesKnown && totalFileSize > 0L) {
                          val now = nowMillis()
                          val totalDone = skippedFileSize + completedPendingBytes + currentFileBytes
                          if (lastSpeedSampleMillis == 0L || now - lastSpeedSampleMillis >= SPEED_SAMPLE_INTERVAL_MS) {
                            lastSpeedSampleMillis = now
                            speedMeter.onBytes(now, totalDone)
                          }
                          if (lastEmitMillis == 0L || now - lastEmitMillis >= PROGRESS_EMIT_INTERVAL_MS) {
                            lastEmitMillis = now
                            lastEmittedBytesDone = totalDone
                            speedMeter.onBytes(now, totalDone)
                            onProgress(buildByteProgressState(totalDone, totalFileSize, speedMeter))
                          }
                        }
                      },
                      onClose = { response.close() },
                    )
                  if (streamError != null) return streamError
                  verifyPartLength(part, responseContentLength ?: expectedFileSize)
                }

                else -> {
                  response.close()
                  val opError = OperationError.HttpError(code)
                  val delayMs = if (retryPolicy.isTransient(opError)) retryPolicy.delayForRetry(retryIndex) else null
                  if (delayMs != null) {
                    retryIndex++
                    retryDelay(delayMs)
                    if (isPaused()) {
                      throw DownloadPausedException(
                        buildPausedState(skippedFileSize + completedPendingBytes + currentFileBytes, completedPendingCount),
                      )
                    }
                    continue
                  }
                  return CacheState(CacheStatus.Error, message = httpErrorMessage(code))
                }
              }
            } catch (paused: DownloadPausedException) {
              throw paused
            } catch (cancelled: CancellationException) {
              throw cancelled
            } catch (io: IOException) {
              if (!coroutineContext.isActive) {
                throw CancellationException("Download cancelled", io)
              }
              if (isPaused()) {
                throw DownloadPausedException(
                  buildPausedState(skippedFileSize + completedPendingBytes + currentFileBytes, completedPendingCount),
                )
              }
              val delayMs = retryPolicy.delayForRetry(retryIndex)
              if (delayMs != null) {
                Timber.w("Transient download failure for ${file.id} in $bookId (retry ${retryIndex + 1}): ${io.message}")
                retryIndex++
                retryDelay(delayMs)
                if (isPaused()) {
                  throw DownloadPausedException(
                    buildPausedState(skippedFileSize + completedPendingBytes + currentFileBytes, completedPendingCount),
                  )
                }
                continue
              }
              Timber.e("Unable to cache media content for $bookId due to: ${io.message}")
              val message = if (io is SocketTimeoutException) stalledMessage() else (io.message ?: "Network error")
              return CacheState(CacheStatus.Error, message = message)
            } finally {
              cancelHandle.dispose()
            }
          }

          coroutineContext.ensureActive()
          if (isPaused()) {
            throw DownloadPausedException(
              buildPausedState(skippedFileSize + completedPendingBytes + currentFileBytes, completedPendingCount),
            )
          }

          if (dest.exists()) {
            dest.delete()
          }
          if (!part.renameTo(dest)) {
            return CacheState(CacheStatus.Error, message = "Unable to finalize cached file")
          }

          completedPendingBytes += currentFileBytes
          completedPendingCount++

          if (allSizesKnown && totalFileSize > 0L) {
            val totalDone = skippedFileSize + completedPendingBytes
            if (totalDone != lastEmittedBytesDone) {
              val now = nowMillis()
              lastEmitMillis = now
              lastEmittedBytesDone = totalDone
              speedMeter.onBytes(now, totalDone)
              onProgress(buildByteProgressState(totalDone, totalFileSize, speedMeter))
            }
          } else if (files.isNotEmpty()) {
            val fraction = ((skippedFiles.size + completedPendingCount).toDouble() / files.size.toDouble()).coerceIn(0.0, 1.0)
            onProgress(CacheState(status = CacheStatus.Caching, progress = fraction))
          }
          break
        }
      }

      return CacheState(CacheStatus.Completed)
    }

    private suspend fun streamResponseToFile(
      responseBodyStream: java.io.InputStream,
      part: File,
      append: Boolean,
      onChunk: suspend (Int) -> Unit,
      onClose: () -> Unit,
    ): CacheState? {
      val output =
        try {
          FileOutputStream(part, append)
        } catch (ex: IOException) {
          onClose()
          Timber.e(ex, "Unable to open partial file $part")
          return CacheState(CacheStatus.Error, message = ex.message ?: "Unable to open partial file")
        }

      try {
        output.use { out ->
          responseBodyStream.use { input ->
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            var read = input.read(buffer)
            while (read >= 0) {
              try {
                out.write(buffer, 0, read)
              } catch (diskEx: IOException) {
                Timber.e(diskEx, "Disk write failed for $part")
                return CacheState(CacheStatus.Error, message = diskEx.message ?: "Disk write failed")
              }
              if (read > 0) {
                onChunk(read)
              }
              read = input.read(buffer)
            }
          }
        }
      } finally {
        onClose()
      }
      return null
    }

    private fun buildByteProgressState(
      bytesDone: Long,
      bytesTotal: Long,
      speedMeter: DownloadSpeedMeter,
    ): CacheState {
      val progressFraction =
        if (bytesTotal > 0L) {
          (bytesDone.toDouble() / bytesTotal.toDouble()).coerceIn(0.0, 1.0)
        } else {
          0.0
        }
      val speed = speedMeter.bytesPerSecond()
      val remaining = (bytesTotal - bytesDone).coerceAtLeast(0L)
      return CacheState(
        status = CacheStatus.Caching,
        progress = progressFraction,
        bytesDone = bytesDone,
        bytesTotal = bytesTotal,
        bytesPerSecond = speed,
        etaSeconds = speedMeter.etaSeconds(remaining),
      )
    }

    private fun declaredResponseBodyLength(response: okhttp3.Response): Long? =
      response
        .header("Content-Length")
        ?.trim()
        ?.toLongOrNull()
        ?.takeIf { it >= 0L }
        ?: response.body.contentLength().takeIf { it >= 0L }

    private fun verifyPartLength(
      part: File,
      expectedLength: Long?,
    ) {
      if (expectedLength == null || expectedLength <= 0L) return
      val actualLength = part.takeIf { it.exists() }?.length() ?: 0L
      if (actualLength < expectedLength) {
        throw IOException("Incomplete download: expected $expectedLength bytes, got $actualLength")
      }
      if (actualLength > expectedLength) {
        part.delete()
        throw IOException("Oversized download: expected $expectedLength bytes, got $actualLength")
      }
    }

    internal fun outOfSpaceMessage(): String =
      runCatching { context.getString(R.string.download_error_out_of_space) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: "Not enough free space"

    private fun stalledMessage(): String =
      runCatching { context.getString(R.string.download_error_stalled) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: "Download timed out"

    private fun httpErrorMessage(code: Int): String =
      runCatching { context.getString(R.string.download_error_http, code) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
        ?: "Server error ($code)"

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
                blurred.copyTo(file, overwrite = true).ensureSrgb()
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
                  val destByName = properties.provideAuthorImagePath(author.name)
                  val _ = destByName.parentFile?.mkdirs()
                  val blurred = image.withBlur(context)
                  val savedByName = blurred.copyTo(destByName, overwrite = true).also { it.ensureSrgb() }
                  if (author.id.isNotBlank()) {
                    val destById = properties.provideAuthorImagePath(author.id)
                    if (destById != destByName) {
                      val _ = destById.parentFile?.mkdirs()
                      val _ = savedByName.copyTo(destById, overwrite = true)
                    }
                  }
                  if (blurred != image) {
                    val _ = blurred.delete()
                  }
                  val _ = image.delete()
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
      channel: MediaChannel,
      fetchedChapters: List<PlayingChapter>,
    ): CacheState {
      // Playlists are only needed by the local cache (grouping); fetchBook deliberately
      // skips them, so resolve them here, only for books actually being cached.
      // Incidental like the cover: a failure here must not lose the downloaded audio.
      val withPlaylists =
        book.libraryId
          ?.let { fetchItemPlaylists(channel, it, book.id) }
          ?.let { book.copy(playlists = it) }
          ?: book

      val reconciled =
        bookRepository
          .fetchBook(withPlaylists.id)
          ?.takeIf { it.id == withPlaylists.id }
          ?.let { cached ->
            withPlaylists.reconcilingLocalFiles(cached) { fileId ->
              isCachedFileValid(properties.provideMediaCachePatch(withPlaylists.id, fileId))
            }
          }
          ?: withPlaylists

      val reconciledFetchedChapters =
        if (reconciled === withPlaylists) {
          fetchedChapters
        } else {
          val reconciledById = reconciled.chapters.associateBy { it.id }
          val remappedChapterIds =
            withPlaylists.chapters
              .zip(reconciled.chapters)
              .filter { (before, after) -> before.id != after.id }
              .associate { (before, after) -> before.id to after.id }
          fetchedChapters.map { chapter ->
            remappedChapterIds[chapter.id]?.let { reconciledById[it] } ?: chapter
          }
        }

      return bookRepository
        .cacheBook(reconciled, reconciledFetchedChapters, emptyList())
        .let { CacheState(CacheStatus.Completed) }
    }

    private suspend fun fetchItemPlaylists(
      channel: MediaChannel,
      libraryId: String,
      itemId: String,
    ): List<BookPlaylist>? =
      try {
        channel.fetchItemPlaylists(libraryId, itemId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Timber.w("Unable to fetch playlists for $itemId: ${e.message}")
        null
      }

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

    private fun isCachedFileValid(file: File): Boolean = file.isFile && file.length() > 0L

    private fun relatedWithFallback(
      chapter: PlayingChapter,
      timeline: FileTimeline,
    ): List<BookFile> =
      findRelatedFiles(chapter, timeline, CHAPTER_FILE_OVERLAP_EPSILON)
        .ifEmpty { findRelatedFiles(chapter, timeline) }

    private fun findRequestedFiles(
      book: DetailedItem,
      requestedChapters: List<PlayingChapter>,
      minOverlap: Double = 0.0,
    ): List<BookFile> =
      requestedChapters
        .flatMap { findRelatedFiles(it, book.files, minOverlap) }
        .distinctBy { it.id }
  }

private class DownloadPausedException(
  val state: CacheState,
) : Exception("Download paused")

internal fun partialFile(dest: File): File = File(dest.parentFile, dest.name + PARTIAL_SUFFIX)

internal fun parseContentRangeTotal(header: String?): Long? {
  val raw = header?.trim() ?: return null
  val match = CONTENT_RANGE_REGEX.matchEntire(raw) ?: return null
  val totalGroup = match.groupValues[3]
  if (totalGroup == "*") return null
  return totalGroup.toLongOrNull()?.takeIf { it > 0L }
}

internal fun isValidContentRange(
  header: String?,
  expectedOffset: Long,
  expectedTotal: Long?,
): Boolean {
  val raw = header?.trim() ?: return false
  val match = CONTENT_RANGE_REGEX.matchEntire(raw) ?: return false
  val start = match.groupValues[1].toLongOrNull() ?: return false
  val end = match.groupValues[2].toLongOrNull() ?: return false
  val totalGroup = match.groupValues[3]
  if (start != expectedOffset || end < start) return false
  if (totalGroup != "*") {
    val total = totalGroup.toLongOrNull() ?: return false
    if (end != total - 1L) return false
    if (expectedTotal != null && expectedTotal > 0L && total != expectedTotal) return false
  } else if (expectedTotal != null && expectedTotal > 0L) {
    if (end != expectedTotal - 1L) return false
  }
  return true
}

internal const val PARTIAL_SUFFIX = ".part"
internal const val TEMP_FILE_SUFFIX = ".tmp"
private const val TEMP_FILE_MAX_AGE_MS = 60L * 60L * 1000L
private const val COPY_BUFFER_SIZE = 64 * 1024
private const val PROGRESS_EMIT_INTERVAL_MS = 500L
private const val SPEED_SAMPLE_INTERVAL_MS = 100L
private const val FREE_SPACE_HEADROOM_BYTES = 100L * 1024L * 1024L
private const val CONNECT_TIMEOUT_SECONDS = 20L
private const val READ_TIMEOUT_SECONDS = 30L
private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
