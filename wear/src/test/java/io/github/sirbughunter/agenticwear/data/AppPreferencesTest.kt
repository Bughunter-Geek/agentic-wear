package io.github.sirbughunter.agenticwear.data

import io.github.sirbughunter.agenticwear.model.TranscriptionEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class AppPreferencesTest {
    @Test
    fun `new installs default to Fluid Speech Pro`() {
        assertEquals(TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO, storedTranscriptionEngine(null))
    }

    @Test
    fun `pop sound defaults to enabled`() {
        assertTrue(AppPreferences.DEFAULT_POP_SOUND_ENABLED)
    }

    @Test
    fun `former Whisper and GPT preferences move to Fluid Speech Pro`() {
        assertEquals(TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO, storedTranscriptionEngine("GPT_TRANSCRIBE"))
        assertEquals(TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO, storedTranscriptionEngine("BRIDGE_WHISPER"))
    }

    @Test
    fun `explicit phonon preference is preserved`() {
        assertEquals(TranscriptionEngine.BRIDGE_PHONON, storedTranscriptionEngine("BRIDGE_PHONON"))
    }

    @Test
    fun `explicit Fluid Speech Pro preference is preserved`() {
        assertEquals(TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO, storedTranscriptionEngine("BRIDGE_FLUID_SPEECH_PRO"))
    }

    @Test
    fun `explicit Bark preference is preserved without changing defaults`() {
        assertEquals(TranscriptionEngine.BRIDGE_BARK_CLEAN, storedTranscriptionEngine("BRIDGE_BARK_CLEAN"))
        assertEquals(TranscriptionEngine.BRIDGE_FLUID_SPEECH_PRO, storedTranscriptionEngine(null))
    }

    @Test
    fun `explicit device speech preference is preserved`() {
        assertEquals(TranscriptionEngine.DEVICE_SPEECH, storedTranscriptionEngine("DEVICE_SPEECH"))
    }

    @Test
    fun `a concurrently delivered event is claimed exactly once`() {
        var storedIds: String? = null
        val executor = Executors.newFixedThreadPool(12)
        try {
            val claims = executor.invokeAll(
                List(24) {
                    Callable {
                        claimHandledEvent(
                            eventId = "same-event",
                            read = { storedIds },
                            write = { storedIds = it },
                        )
                    }
                },
            ).map { it.get() }

            assertEquals(1, claims.count { it })
            assertTrue(claims.any { it })
            assertFalse(claims.dropWhile { !it }.drop(1).any { it })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `cancelled transcription ids are deduplicated and bounded`() {
        val existing = (1..16).map { "request-$it" }

        assertEquals(
            (2..16).map { "request-$it" } + "request-17",
            appendBoundedRequestId(existing, "request-17"),
        )
        assertEquals(
            (1..15).map { "request-$it" } + "request-16",
            appendBoundedRequestId(existing, "request-16"),
        )
    }

    @Test
    fun `all read-aloud volume presets including max persist and clamp legacy boosts`() {
        val data = mutableMapOf<String, Any?>()
        val prefs = memoryPreferences(data)

        val writer = AppPreferences(prefs)
        assertEquals(1.0f, AppPreferences(prefs).readAloudVolume, 0.001f)
        data["read_aloud_volume"] = 1.6f
        assertEquals(1.6f, writer.readAloudVolume, 0.001f)
        for (preset in listOf(0f, 0.03f, 0.5f, 1.0f, 1.61f, 2.0f)) {
            writer.readAloudVolume = preset
            assertEquals(preset, AppPreferences(prefs).readAloudVolume, 0.001f)
        }
        writer.readAloudVolume = 3.5f
        assertEquals(2.0f, AppPreferences(prefs).readAloudVolume, 0.001f)
        writer.readAloudVolume = Float.NaN
        assertEquals(1.0f, AppPreferences(prefs).readAloudVolume, 0.001f)
    }

    @Test fun captureAndMaskDefaultsFollowTheInstalledTrackAndKeepExplicitChoices() {
        val data = mutableMapOf<String, Any?>()
        val stored = memoryPreferences(data)
        val public = AppPreferences(stored, publicTrack = true)
        val privateBuild = AppPreferences(stored, publicTrack = false)
        assertFalse(public.watchCaptureEnabled)
        assertTrue(public.watchCapturePrivacyMask)
        assertTrue(privateBuild.watchCaptureEnabled)
        assertFalse(privateBuild.watchCapturePrivacyMask)
        public.watchCaptureEnabled = true
        public.watchCapturePrivacyMask = false
        privateBuild.watchCaptureEnabled = false
        privateBuild.watchCapturePrivacyMask = true
        assertTrue(AppPreferences(stored, true).watchCaptureEnabled)
        assertFalse(AppPreferences(stored, true).watchCapturePrivacyMask)
        assertFalse(AppPreferences(stored, false).watchCaptureEnabled)
        assertTrue(AppPreferences(stored, false).watchCapturePrivacyMask)
        val prior = AppPreferences(memoryPreferences(mutableMapOf("watch_capture_privacy_mask" to false)), true)
        assertFalse(prior.watchCapturePrivacyMask)
    }

    private fun memoryPreferences(data: MutableMap<String, Any?>): SharedPreferences {
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "contains" -> data.containsKey(args[0] as String)
                "getBoolean" -> (data[args[0] as String] as? Boolean) ?: args[1]
                "getFloat" -> (data[args[0] as String] as? Float) ?: (args[1] as Float)
                "edit" -> {
                    val changes = mutableMapOf<String, Any?>()
                    Proxy.newProxyInstance(
                        SharedPreferences.Editor::class.java.classLoader,
                        arrayOf(SharedPreferences.Editor::class.java),
                    ) { proxy, m, a ->
                        when (m.name) {
                            "putBoolean" -> { changes[a[0] as String] = a[1] as Boolean; proxy }
                            "putFloat" -> { changes[a[0] as String] = a[1] as Float; proxy }
                            "remove" -> { changes[a[0] as String] = null; proxy }
                            "commit", "apply" -> {
                                changes.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
                                if (m.name == "commit") true else null
                            }
                            else -> error("Unexpected editor method ${m.name}")
                        }
                    } as SharedPreferences.Editor
                }
                else -> error("Unexpected preferences method ${method.name}")
            }
        } as SharedPreferences
    }
}
