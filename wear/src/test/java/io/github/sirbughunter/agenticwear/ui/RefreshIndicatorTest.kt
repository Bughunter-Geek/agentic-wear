package io.github.sirbughunter.agenticwear.ui
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class RefreshIndicatorTest {
 @Test fun `spinner ends at twenty seconds while late inventory completes`() = runTest {
  var spinning = true
  val job = async { withRefreshIndicator({ spinning = false }) { delay(28_850); "inventory" } }
  advanceTimeBy(19_999); runCurrent(); assertTrue(spinning)
  advanceTimeBy(1); runCurrent(); assertFalse(spinning); assertFalse(job.isCompleted)
  assertEquals("inventory", job.await())
 }
 @Test fun `fast reply stops spinner immediately`() = runTest {
  var spinning = true
  assertEquals("inventory", withRefreshIndicator({ spinning = false }) { delay(150); "inventory" })
  assertFalse(spinning); assertEquals(150L, currentTime)
 }
 @Test fun `cancellation stops spinner and cancels timer`() = runTest {
  var spinning = true
  val job = launch { withRefreshIndicator({ spinning = false }) { awaitCancellation() } }
  runCurrent(); job.cancelAndJoin(); assertFalse(spinning)
  advanceUntilIdle(); assertEquals(0L, currentTime)
 }
}
