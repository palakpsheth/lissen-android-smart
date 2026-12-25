package org.grakovne.lissen.content.outbox

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProgressChangeNotifierTest {
  @Test
  fun `delivers the changed book ids to collectors`() =
    runTest {
      val notifier = ProgressChangeNotifier()
      val received = mutableListOf<Set<String>>()
      val job = launch(UnconfinedTestDispatcher(testScheduler)) { notifier.changes.collect { received += it } }

      notifier.notify(setOf("b1", "b2"))

      assertEquals(listOf(setOf("b1", "b2")), received)
      job.cancel()
    }

  @Test
  fun `ignores empty change sets`() =
    runTest {
      val notifier = ProgressChangeNotifier()
      val received = mutableListOf<Set<String>>()
      val job = launch(UnconfinedTestDispatcher(testScheduler)) { notifier.changes.collect { received += it } }

      notifier.notify(emptySet())
      notifier.clear()

      assertEquals(emptyList<Set<String>>(), received)
      job.cancel()
    }
}
