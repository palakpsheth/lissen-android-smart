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
    suspend fun uploadOnce(excluding: String?): OfflineSessionUploadResult {
      val generation = outboxGate.generation()
      val pending = offlineSessions.fetch().filterNot { it.id == excluding }

      if (pending.isEmpty()) return OfflineSessionUploadResult.Acknowledged

      val deviceId = sessionPreferences.getDeviceId()
      val batches = pending.chunked(MAX_SESSIONS_PER_BATCH)
      Timber.d("Uploading ${pending.size} pending offline session(s) in ${batches.size} batch(es)")

      var permanentError: OperationError? = null

      for (batch in batches) {
        if (outboxGate.generation() != generation) {
          return OfflineSessionUploadResult.Acknowledged
        }
        when (val outcome = uploadBatch(batch, deviceId, generation)) {
          OfflineSessionUploadResult.Acknowledged -> {
            Unit
          }

          is OfflineSessionUploadResult.TransientError -> {
            return outcome
          }

          is OfflineSessionUploadResult.PermanentError -> {
            if (permanentError == null) {
              permanentError = outcome.error
            }
          }
        }
      }

      return permanentError?.let(OfflineSessionUploadResult::PermanentError)
        ?: OfflineSessionUploadResult.Acknowledged
    }

    private suspend fun uploadBatch(
      batch: List<OfflineSession>,
      deviceId: String,
      generation: Long,
    ): OfflineSessionUploadResult =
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
              OfflineSessionUploadResult.Acknowledged
            } else if (expectedIds != respondedIds) {
              OfflineSessionUploadResult.TransientError(OperationError.InternalError)
            } else {
              OfflineSessionUploadResult.Acknowledged
            }
          },
          onFailure = { error ->
            val retry = error.code.isTransient()
            Timber.w("Unable to upload offline sessions: ${error.code}; retry=$retry")
            if (retry) {
              OfflineSessionUploadResult.TransientError(error.code)
            } else {
              OfflineSessionUploadResult.PermanentError(error.code)
            }
          },
        )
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
