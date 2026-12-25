package org.grakovne.lissen.content.outbox

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Coordinates short DB-only critical sections with an atomic session generation counter.
 *
 * `dbMutex` must wrap only leaf Room read-modify-write operations and must never be held
 * across HTTP I/O, coroutine job `cancelAndJoin()`, or `onEnqueued` listener callbacks.
 */
@Singleton
class OutboxGate
  @Inject
  constructor() {
    val sessionGeneration = AtomicLong(0L)
    val dbMutex = Mutex()
    private val lastWriteToken = AtomicLong(0L)

    fun generation(): Long = sessionGeneration.get()

    fun nextGeneration(): Long = sessionGeneration.incrementAndGet()

    fun nextWriteToken(
      now: Long,
      existingUpdatedAt: Long?,
    ): Long {
      val counter: AtomicLong? = lastWriteToken
      if (counter == null) {
        return maxOf(now, (existingUpdatedAt ?: 0L) + 1L)
      }
      return counter.updateAndGet { prev ->
        maxOf(now, (existingUpdatedAt ?: 0L) + 1L, prev + 1L)
      }
    }

    @PublishedApi
    internal class HeldDbLock(
      val gate: OutboxGate,
      @Volatile var ownerJob: Job? = null,
    ) : AbstractCoroutineContextElement(Key) {
      companion object Key : CoroutineContext.Key<HeldDbLock>
    }

    @PublishedApi
    internal suspend fun lockDb() {
      dbMutex.lock()
    }

    @PublishedApi
    internal fun unlockDb() {
      dbMutex.unlock()
    }

    suspend inline fun <T> withDbLock(crossinline block: suspend () -> T): T {
      val currentJob = currentCoroutineContext()[Job]
      val held = currentCoroutineContext()[HeldDbLock]
      if (held != null && held.gate === this && held.ownerJob === currentJob) {
        return block()
      }
      lockDb()
      return try {
        val lockElement = HeldDbLock(this)
        withContext(lockElement) {
          lockElement.ownerJob = currentCoroutineContext()[Job]
          block()
        }
      } finally {
        unlockDb()
      }
    }

    internal suspend inline fun <T> withHeldLockInCurrentJob(crossinline block: suspend () -> T): T {
      val held = currentCoroutineContext()[HeldDbLock]
      check(held != null && held.gate === this && dbMutex.isLocked) {
        "withHeldLockInCurrentJob requires this OutboxGate lock to be held"
      }
      if (held.ownerJob === currentCoroutineContext()[Job]) {
        return block()
      }
      val txLock = HeldDbLock(this)
      return withContext(txLock) {
        txLock.ownerJob = currentCoroutineContext()[Job]
        block()
      }
    }

    suspend inline fun <T> withDbLockIfGeneration(
      expectedGeneration: Long,
      crossinline block: suspend () -> T,
    ): T? =
      withDbLock {
        if (generation() == expectedGeneration) {
          block()
        } else {
          null
        }
      }
  }
