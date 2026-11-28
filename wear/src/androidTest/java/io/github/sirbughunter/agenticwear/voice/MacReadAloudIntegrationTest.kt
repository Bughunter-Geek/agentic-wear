package io.github.sirbughunter.agenticwear.voice

import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import io.github.sirbughunter.agenticwear.MainActivity
import io.github.sirbughunter.agenticwear.data.CryptoBox
import io.github.sirbughunter.agenticwear.data.Pairing
import io.github.sirbughunter.agenticwear.data.PairingAuthenticator
import io.github.sirbughunter.agenticwear.data.RelayApi
import io.github.sirbughunter.agenticwear.data.SecurePairingStore
import java.net.URL
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt-in, generated pairing and loopback relay on the owned emulator; never uses the user's Watch. */
class MacReadAloudIntegrationTest {
    @Test fun realPairingEncryptedRelayMacVoiceAndWatchAudioTrack() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("fixturePort")?.toIntOrNull()
        val gate = args.getString("fixtureGate")?.toIntOrNull()
        assumeTrue(port != null && gate != null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val pairer = PairingAuthenticator.fromCode("WUFF2345")
        val pair = withContext(Dispatchers.IO) {
            try { RelayApi(context).completePairing("http://127.0.0.1:$port", pairer, CryptoBox(context).publicKeyBase64(), null) }
            finally { pairer.clear() }
        }
        SecurePairingStore(context).write(Pairing("http://127.0.0.1:$port", pair.pairId, pair.watchCredential, pair.bridgePublicKey))
        withTimeout(15_000) {
            while (true) {
                val ready = withContext(Dispatchers.IO) { runCatching { URL("http://127.0.0.1:$gate/ready").readText() == "ready" }.getOrDefault(false) }
                if (ready) break
                delay(100)
            }
        }
        val transport = ReadAloudTransport(context)
        val id = UUID.randomUUID().toString()
        val first = withContext(Dispatchers.IO) { transport.connected { transport.chunk(id, 0, "Agentic Wear can read this reply aloud.") } }
        assertFalse(first.done); assertTrue(first.pcm.size > 0 && first.pcm.any { it.toInt() != 0 })
        withContext(Dispatchers.IO) { transport.stop(id) }
        ActivityScenario.launch(MainActivity::class.java).use {
            val speaker = MacReadAloudSpeaker(context)
            val events = CopyOnWriteArrayList<String>()
            val completed = CountDownLatch(1)
            try {
                instrumentation.runOnMainSync {
                    speaker.speak("This older stream should be cancelled. ".repeat(20), { events.add("old-done") }, { events.add("old-failed") }, {})
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        speaker.stop()
                        speaker.speak("The new reply is ready.", { events.add("new-done"); completed.countDown() },
                            { events.add("new-failed"); completed.countDown() }, { if (it.startsWith("Reading")) events.add("new-playing") })
                    }, 100)
                }
                assertTrue("Playback timed out: $events", completed.await(90, TimeUnit.SECONDS))
                assertEquals(listOf("new-playing", "new-done"), events.toList())
            } finally { instrumentation.runOnMainSync { speaker.shutdown() } }
        }
    }
}
