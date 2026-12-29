package org.grakovne.lissen.content.cache.common

import org.grakovne.lissen.domain.DetailedItem
import kotlin.math.abs

private const val DURATION_TOLERANCE_SECONDS = 1.0

fun DetailedItem.reconcilingLocalFiles(
  cached: DetailedItem,
  isFileOnDisk: (String) -> Boolean,
): DetailedItem {
  if (files.isEmpty()) return this

  val onDiskMemo = HashMap<String, Boolean>()

  fun onDisk(fileId: String): Boolean = onDiskMemo.getOrPut(fileId) { isFileOnDisk(fileId) }

  val resolvedLocalIds = arrayOfNulls<String>(files.size)
  val usedLocalIds = HashSet<String>()
  val remappedIds = LinkedHashMap<String, String>()

  // Pass 1: exact remoteFile.id already exists on disk.
  for ((index, remoteFile) in files.withIndex()) {
    if (remoteFile.id !in usedLocalIds && onDisk(remoteFile.id)) {
      resolvedLocalIds[index] = remoteFile.id
      usedLocalIds.add(remoteFile.id)
    }
  }

  // Pass 2: positional match when file count is unchanged.
  if (files.size == cached.files.size) {
    for (index in files.indices) {
      if (resolvedLocalIds[index] != null) continue
      val remoteFile = files[index]
      val localFile = cached.files[index]
      if (
        localFile.id !in usedLocalIds &&
        onDisk(localFile.id) &&
        localFile.mimeType == remoteFile.mimeType &&
        durationsMatch(localFile.duration, remoteFile.duration) &&
        sizesMatch(localFile.size, remoteFile.size)
      ) {
        resolvedLocalIds[index] = localFile.id
        usedLocalIds.add(localFile.id)
        if (remoteFile.id != localFile.id) {
          remappedIds[remoteFile.id] = localFile.id
        }
      }
    }
  }

  // Pass 3: unique 1-to-1 metadata match across remaining unused on-disk local files.
  val availableLocals =
    cached.files
      .filter { it.id !in usedLocalIds && onDisk(it.id) }
      .distinctBy { it.id }

  if (availableLocals.isNotEmpty()) {
    val unresolvedIndices = files.indices.filter { resolvedLocalIds[it] == null }
    val candidatesByRemoteIndex =
      unresolvedIndices.associateWith { index ->
        val remoteFile = files[index]
        availableLocals.filter { localFile ->
          localFile.name == remoteFile.name &&
            localFile.mimeType == remoteFile.mimeType &&
            durationsMatch(localFile.duration, remoteFile.duration) &&
            sizesMatch(localFile.size, remoteFile.size)
        }
      }

    val remoteMatchCountByLocalId = HashMap<String, Int>()
    for (candidates in candidatesByRemoteIndex.values) {
      for (candidate in candidates) {
        remoteMatchCountByLocalId[candidate.id] = (remoteMatchCountByLocalId[candidate.id] ?: 0) + 1
      }
    }

    for (index in unresolvedIndices) {
      val candidates = candidatesByRemoteIndex[index] ?: continue
      val single = candidates.singleOrNull() ?: continue
      if (remoteMatchCountByLocalId[single.id] == 1 && single.id !in usedLocalIds) {
        val remoteFile = files[index]
        resolvedLocalIds[index] = single.id
        usedLocalIds.add(single.id)
        if (remoteFile.id != single.id) {
          remappedIds[remoteFile.id] = single.id
        }
      }
    }
  }

  if (remappedIds.isEmpty()) return this

  val reconciledFiles =
    files.mapIndexed { index, remoteFile ->
      val localId = resolvedLocalIds[index]
      if (localId != null && localId != remoteFile.id) {
        remoteFile.copy(id = localId)
      } else {
        remoteFile
      }
    }

  val cachedChapterIds = cached.chapters.mapTo(HashSet()) { it.id }
  val reconciledChapters =
    chapters.map { chapter ->
      val localFileId = remappedIds[chapter.id]
      if (localFileId != null && localFileId in cachedChapterIds) {
        chapter.copy(id = localFileId)
      } else {
        chapter
      }
    }

  return copy(
    files = reconciledFiles,
    chapters = reconciledChapters,
  )
}

private fun durationsMatch(
  localDuration: Double,
  remoteDuration: Double,
): Boolean = abs(localDuration - remoteDuration) <= DURATION_TOLERANCE_SECONDS

private fun sizesMatch(
  localSize: Long?,
  remoteSize: Long?,
): Boolean =
  if (localSize != null && localSize > 0L && remoteSize != null && remoteSize > 0L) {
    localSize == remoteSize
  } else {
    true
  }
