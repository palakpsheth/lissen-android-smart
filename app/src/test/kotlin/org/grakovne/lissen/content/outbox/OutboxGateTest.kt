package org.grakovne.lissen.content.outbox

import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class OutboxGateTest {
  @Test
  fun `generation starts at zero and advances atomically`() {
    val gate = OutboxGate()

    assertEquals(0L, gate.generation())
    assertEquals(1L, gate.nextGeneration())
    assertEquals(1L, gate.generation())
    assertEquals(2L, gate.sessionGeneration.incrementAndGet())
    assertEquals(2L, gate.generation())
  }

  @Test
  fun `withDbLock serializes concurrent coroutines`() =
    runTest {
      val gate = OutboxGate()
      val activeInsideLock = AtomicInteger(0)
      var maxObservedConcurrency = 0
      val enteredFirst = CompletableDeferred<Unit>()
      val releaseFirst = CompletableDeferred<Unit>()

      val first =
        async {
          gate.withDbLock {
            val nowActive = activeInsideLock.incrementAndGet()
            maxObservedConcurrency = maxOf(maxObservedConcurrency, nowActive)
            enteredFirst.complete(Unit)
            releaseFirst.await()
            activeInsideLock.decrementAndGet()
            "first"
          }
        }

      enteredFirst.await()
      assertTrue(gate.dbMutex.isLocked)

      val second =
        async {
          gate.withDbLock {
            val nowActive = activeInsideLock.incrementAndGet()
            maxObservedConcurrency = maxOf(maxObservedConcurrency, nowActive)
            yield()
            activeInsideLock.decrementAndGet()
            "second"
          }
        }

      yield()
      assertFalse(second.isCompleted)

      releaseFirst.complete(Unit)

      assertEquals("first", first.await())
      assertEquals("second", second.await())
      assertEquals(1, maxObservedConcurrency)
      assertFalse(gate.dbMutex.isLocked)
    }

  @Test
  fun `withDbLock allows nested calls on the same coroutine without deadlocking`() =
    runTest {
      val gate = OutboxGate()

      val result =
        gate.withDbLock {
          assertTrue(gate.dbMutex.isLocked)
          gate.withDbLock {
            "nested-ok"
          }
        }

      assertEquals("nested-ok", result)
      assertFalse(gate.dbMutex.isLocked)
    }

  @Test
  fun `withDbLockIfGeneration commits only when generation matches`() =
    runTest {
      val gate = OutboxGate()
      val snapshot = gate.generation()

      assertEquals("committed", gate.withDbLockIfGeneration(snapshot) { "committed" })

      gate.nextGeneration()

      assertNull(gate.withDbLockIfGeneration(snapshot) { "stale" })
    }

  @Test
  fun `withDbLock executes block even on a relaxed mock gate`() =
    runTest {
      val relaxedGate = mockk<OutboxGate>(relaxed = true)
      var executed = false

      relaxedGate.withDbLock {
        executed = true
      }

      assertTrue(executed)
    }

  @Test
  fun `withDbLock does not allow spawned child job to bypass mutex reentrantly`() =
    runTest {
      val gate = OutboxGate()
      val childEntered = CompletableDeferred<Unit>()
      val releaseParent = CompletableDeferred<Unit>()
      var childCompletedWhileParentLocked = false

      val parent =
        async {
          gate.withDbLock {
            val detachedChild =
              CoroutineScope(kotlin.coroutines.coroutineContext + SupervisorJob()).async {
                childEntered.complete(Unit)
                gate.withDbLock {
                  "child"
                }
              }
            childEntered.await()
            yield()
            childCompletedWhileParentLocked = detachedChild.isCompleted
            releaseParent.complete(Unit)
            detachedChild
          }
        }

      releaseParent.await()
      val detachedChild = parent.await()
      assertFalse(childCompletedWhileParentLocked)
      assertEquals("child", detachedChild.await())
      assertFalse(gate.dbMutex.isLocked)
    }
}
