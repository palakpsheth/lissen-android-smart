package org.grakovne.lissen.playback.service

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.grakovne.lissen.channel.common.OperationError
import org.grakovne.lissen.channel.common.isTransientFailure
import org.grakovne.lissen.content.LissenMediaProvider
import org.grakovne.lissen.content.cache.persistent.api.OfflineSessionRepository
import org.grakovne.lissen.content.outbox.OutboxGate
import org.grakovne.lissen.domain.OfflineSession
import org.grakovne.lissen.persistence.preferences.SessionPreferences
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

sealed interface OfflineSessionUploadResult {
  data object Acknowledged : OfflineSessionUploadResult

  data class TransientError(
    val error: OperationError,
  ) : OfflineSessionUploadResult

  data class PermanentError(
    val error: OperationError,
  ) : OfflineSessionUploadResult
}

/** Uploads completed offline playback sessions for the unified outbox processor. */
@Singleton
class OfflineSessionSyncService
  @Inject
  constructor(
    private val offlineSessions: OfflineSessionRepository,
    private val mediaProvider: LissenMediaProvider,
    private val sessionPreferences: SessionPreferences,
    private val outboxGate: OutboxGate,
  ) {
    constructor(
      offlineSessions: OfflineSessionRepository,
      mediaProvider: LissenMediaProvider,
      sessionPreferences: SessionPreferences,
    ) : this(
      offlineSessions = offlineSessions,
      mediaProvider = mediaProvider,
      sessionPreferences = sessionPreferences,
      outboxGate = OutboxGate(),
    )

    private val scope =
      CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
          CoroutineExceptionHandler { _, throwable ->
            Timber.e(throwable, "Offline session cleanup failed, ignoring")
          },
      )

    /** For a logout: there is no account left to upload the rows to. */
    fun dropAllSessions(): Job =
      scope.launch {
        offlineSessions.dropAll()
        mediaProvider.dropFinishedMarks()
      }

    /**
     * Uploads all pending offline sessions except [excluding].
     * Stops at the first transient failure and records permanent failures without retrying them forever.
     */
    suspend fun uploadOnce(excluding: String?): OfflineSessionUploadResult = uploadOnceWithIds(excluding = excluding).first

    /**
     * Uploads all pending offline sessions except [excluding] and returns the set of [OfflineSession.libraryItemId]s
     * acknowledged and dropped during this pass.
     */
    suspend fun uploadOnceWithIds(excluding: String?): Pair<OfflineSessionUploadResult, Set<String>> =
      uploadOnceWithIds(excluding = excluding, snapshot = null, expectedGeneration = null)

    suspend fun uploadOnceWithIds(
      excluding: String?,
      snapshot: List<OfflineSession>?,
      expectedGeneration: Long? = null,
    ): Pair<OfflineSessionUploadResult, Set<String>> {
      val generation = expectedGeneration ?: outboxGate.generation()
      if (outboxGate.generation() != generation) {
        return OfflineSessionUploadResult.Acknowledged to emptySet()
      }
      val source = snapshot ?: offlineSessions.fetch()
      val pending = orderSessionsForUpload(source.filterNot { it.id == excluding })

      if (pending.isEmpty()) return OfflineSessionUploadResult.Acknowledged to emptySet()

      val deviceId = sessionPreferences.getDeviceId()
      val batches = pending.chunked(MAX_SESSIONS_PER_BATCH)
      Timber.d("Uploading ${pending.size} pending offline session(s) in ${batches.size} batch(es)")

      var permanentError: OperationError? = null
      val uploadedBookIds = linkedSetOf<String>()

      for (batch in batches) {
        if (outboxGate.generation() != generation) {
          return OfflineSessionUploadResult.Acknowledged to emptySet()
        }
        val (outcome, batchBookIds) = uploadBatch(batch, deviceId, generation)
        uploadedBookIds += batchBookIds
        when (outcome) {
          OfflineSessionUploadResult.Acknowledged -> {}

          is OfflineSessionUploadResult.TransientError -> {
            return outcome to uploadedBookIds
          }

          is OfflineSessionUploadResult.PermanentError -> {
            if (permanentError == null) {
              permanentError = outcome.error
            }
          }
        }
      }

      val finalResult =
        permanentError?.let(OfflineSessionUploadResult::PermanentError)
          ?: OfflineSessionUploadResult.Acknowledged
      return finalResult to uploadedBookIds
    }

    private suspend fun uploadBatch(
      batch: List<OfflineSession>,
      deviceId: String,
      generation: Long,
    ): Pair<OfflineSessionUploadResult, Set<String>> =
      mediaProvider
        .syncOfflineSessions(batch, deviceId)
        .foldAsync(
          onSuccess = { results ->
            results
              .filterNot { it.success }
              .forEach { Timber.w("Server rejected offline session ${it.id}: ${it.error}") }

            val expectedIds = batch.map { it.id }.toSet()
            val respondedIds = results.map { it.id }.toSet() intersect expectedIds
            val committed =
              outboxGate.withDbLockIfGeneration(generation) {
                offlineSessions.drop(respondedIds)
                true
              }
            if (committed == null) {
              OfflineSessionUploadResult.Acknowledged to emptySet()
            } else {
              val acknowledgedBooks =
                batch
                  .asSequence()
                  .filter { it.id in respondedIds }
                  .map { it.libraryItemId }
                  .filter { it.isNotBlank() }
                  .toSet()
              if (expectedIds != respondedIds) {
                OfflineSessionUploadResult.TransientError(OperationError.InternalError) to acknowledgedBooks
              } else {
                OfflineSessionUploadResult.Acknowledged to acknowledgedBooks
              }
            }
          },
          onFailure = { error ->
            val retry = error.code.isTransient()
            Timber.w("Unable to upload offline sessions: ${error.code}; retry=$retry")
            val failure =
              if (retry) {
                OfflineSessionUploadResult.TransientError(error.code)
              } else {
                OfflineSessionUploadResult.PermanentError(error.code)
              }
            failure to emptySet()
          },
        )
  }

/**
 * Orders sessions for the same `(libraryItemId, episodeId)` descending by [OfflineSession.updatedAt]
 * (newest first) so Audiobookshelf 2.37.1's initial-insert `Date.now()` progress stamp adopts the
 * newest position while still recording older sessions' listening stats.
 */
internal fun orderSessionsForUpload(sessions: List<OfflineSession>): List<OfflineSession> {
  if (sessions.size <= 1) return sessions
  return sessions
    .groupBy { it.libraryItemId to it.episodeId }
    .values
    .sortedBy { group -> group.minOf { it.startedAt } }
    .flatMap { group ->
      group.sortedWith(
        compareByDescending<OfflineSession> { it.updatedAt }
          .thenByDescending { it.startedAt },
      )
    }
}

/** Only these errors are worth retrying on their own. Anything else marks the outbox row blocked. */
internal fun OperationError.isTransient(): Boolean = isTransientFailure()

internal fun retryDelayMillis(attempt: Int): Long =
  (INITIAL_RETRY_DELAY_MS * (1L shl attempt.coerceIn(0, MAX_RETRY_EXPONENT)))
    .coerceAtMost(MAX_RETRY_DELAY_MS)

private const val MAX_SESSIONS_PER_BATCH = 20
private const val INITIAL_RETRY_DELAY_MS = 5_000L
private const val MAX_RETRY_DELAY_MS = 5 * 60_000L
private const val MAX_RETRY_EXPONENT = 6
