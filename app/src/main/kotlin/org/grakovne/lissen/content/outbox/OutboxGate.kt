package org.grakovne.lissen.content.outbox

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

    fun generation(): Long = sessionGeneration.get()

    fun nextGeneration(): Long = sessionGeneration.incrementAndGet()

    @PublishedApi
    internal class HeldDbLock(
      val gate: OutboxGate,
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
      if (currentCoroutineContext()[HeldDbLock]?.gate === this) {
        return block()
      }
      lockDb()
      return try {
        withContext(HeldDbLock(this)) {
          block()
        }
      } finally {
        unlockDb()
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
