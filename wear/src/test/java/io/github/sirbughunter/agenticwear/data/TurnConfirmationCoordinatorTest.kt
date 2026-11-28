package io.github.sirbughunter.agenticwear.data
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
@OptIn(ExperimentalCoroutinesApi::class)
class TurnConfirmationCoordinatorTest {
 @Test fun `reused same ID joins live original without starting another delivery`() = runTest {
  val c = TurnConfirmationCoordinator(); val gate = CompletableDeferred<Unit>(); var sends = 0
  val initial = async { c.run("old-id") { sends++; gate.await(); "accepted-chat" } }
  runCurrent()
  val reused = async { c.joinIfActive("old-id") }; runCurrent()
  assertEquals(1, sends)
  gate.complete(Unit)
  assertEquals("accepted-chat", initial.await())
  assertEquals("accepted-chat", reused.await())
  assertNull(c.joinIfActive("old-id"))
 }
 @Test fun `concurrent checks share one send and receipt`() = runTest {
  val c = TurnConfirmationCoordinator(); val gate = CompletableDeferred<Unit>(); var sends = 0
  val first = async { c.run("one") { sends++; gate.await(); "chat" } }
  runCurrent()
  val second = async { c.run("one") { error("Duplicate send") } }; runCurrent()
  assertTrue(c.contains("one")); gate.complete(Unit)
  assertEquals("chat", first.await()); assertEquals("chat", second.await()); assertEquals(1, sends)
  assertFalse(c.contains("one"))
 }
 @Test fun `cancelled follower leaves original delivery running`() = runTest {
  val c = TurnConfirmationCoordinator(); val gate = CompletableDeferred<Unit>()
  val first = async { c.run("one") { gate.await(); "chat" } }; runCurrent()
  val second = async { c.run("one") { error("Duplicate") } }; runCurrent(); second.cancelAndJoin()
  assertTrue(c.contains("one")); gate.complete(Unit); assertEquals("chat", first.await())
 }
 @Test fun `failure reaches all waiters and permits later retry`() = runTest {
  val c = TurnConfirmationCoordinator(); val gate = CompletableDeferred<Unit>()
  val first = async { runCatching { c.run("one") { gate.await(); error("offline") } } }; runCurrent()
  val second = async { runCatching { c.run("one") { error("Duplicate") } } }; runCurrent()
  gate.complete(Unit)
  assertEquals("offline", first.await().exceptionOrNull()?.message)
  assertEquals("offline", second.await().exceptionOrNull()?.message)
  assertEquals("chat", c.run("one") { "chat" })
 }
}
