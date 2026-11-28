package io.github.sirbughunter.agenticwear.update

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class VerifiedUpdateDownloadTest {
    private val bytes = "signed-apk-fixture-content".toByteArray()
    private val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val release = AppRelease(64, "test", "https://example.com/update", hash, bytes.size.toLong())
    private val dir = Files.createTempDirectory("update-test").toFile().apply { deleteOnExit() }
    private val part get() = File(dir, "partial")
    private val apk get() = File(dir, "verified")
    private var verified = 0
    @Test fun duplicateChunkPercentagesAreRemovedAndCompletionFollowsVerification() {
        val data = ByteArray(2_000_000) { it.toByte() }
        val digest = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
        val offer = release.copy(sha256 = digest, apkSize = data.size.toLong())
        val progress = mutableListOf<Int>()
        verifiedUpdateDownload(part, apk, offer, data.size.toLong(), { connection(data) }, {},
            { value -> if (value == 100) assertEquals(1, verified); progress += value }, { verified++ })
        assertEquals((0..100).toList(), progress)
        assertArrayEquals(data, apk.readBytes())
    }
    private fun connection(data: ByteArray, range: String? = null) = object : HttpURLConnection(URL(release.apkUrl)) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = if (range == null) 200 else 206
        override fun getHeaderField(name: String?) = if (name == "Content-Range") range else null
        override fun getContentLengthLong() = data.size.toLong()
        override fun getInputStream() = ByteArrayInputStream(data)
    }
    private fun run(open: (Long) -> HttpURLConnection, active: () -> Unit = {}, restart: () -> Boolean = { false }): File =
        verifiedUpdateDownload(part, apk, release, 1024, open, active, {}, { verified++ }, restart)
    @Test fun interruptedTransferResumesAndVerifiesBeforeInstall() {
        var requests = 0
        val file = run({ offset -> requests++
            if (requests == 1) connection(bytes.copyOfRange(0, 7))
            else { assertEquals(7L, offset); connection(bytes.copyOfRange(7, bytes.size), "bytes 7-${bytes.size - 1}/${bytes.size}") }
        })
        assertArrayEquals(bytes, file.readBytes()); assertEquals(1, verified); assertEquals(2, requests)
    }
    @Test fun lateWifiUpgradeResumesThePartialOnTheNewRouteAndStillVerifiesTheWholeApk() {
        val routes = UpdateNetworkRoute<String>()
        var requests = 0
        var connectionRoute: String? = null
        val file = run({ offset ->
            connectionRoute = routes.current()
            if (++requests == 1) {
                assertNull(routes.current())
                object : HttpURLConnection(URL(release.apkUrl)) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = 200
                    override fun getContentLengthLong() = bytes.size.toLong()
                    override fun getInputStream() = object : java.io.InputStream() {
                        private var delivered = false
                        override fun read(): Int = throw IOException("Route upgraded")
                        override fun read(buffer: ByteArray, start: Int, length: Int): Int {
                            if (delivered) fail("Must resume on Wi-Fi before reading from the previous route again")
                            delivered = true
                            bytes.copyInto(buffer, start, 0, 7)
                            routes.available("wifi", UpdateTransport.WIFI)
                            return 7
                        }
                    }
                }
            } else {
                assertEquals("wifi", routes.current()); assertEquals(7L, offset)
                connection(bytes.copyOfRange(7, bytes.size), "bytes 7-${bytes.size - 1}/${bytes.size}")
            }
        }, restart = { connectionRoute != routes.current() })
        assertArrayEquals(bytes, file.readBytes()); assertEquals(2, requests); assertEquals(1, verified)
    }
    @Test fun serverIgnoringRangeRestartsSafely() {
        part.writeBytes(bytes.copyOfRange(0, 5)); run({ assertEquals(5L, it); connection(bytes) })
        assertArrayEquals(bytes, apk.readBytes()); assertEquals(1, verified)
    }
    @Test fun processRestartUsesCompletedPartialWithoutAnotherDownload() {
        part.writeBytes(bytes); run({ fail("No request needed"); connection(bytes) }); assertEquals(1, verified)
    }
    @Test fun networkLossKeepsOnlyPartialForNextAttempt() {
        part.writeBytes(bytes.copyOfRange(0, 5))
        try { run({ throw IOException("Offline") }); fail() } catch (_: IOException) {}
        assertEquals(5L, part.length()); assertFalse(apk.exists()); assertEquals(0, verified)
        run({ connection(bytes.copyOfRange(5, bytes.size), "bytes 5-${bytes.size-1}/${bytes.size}") }); assertEquals(1, verified)
    }
    @Test fun badRangeCannotProduceInstallableFile() {
        part.writeBytes(bytes.copyOfRange(0, 5))
        try { run({ connection(bytes, "bytes 0-${bytes.size-1}/${bytes.size}") }); fail() } catch (_: IOException) {}
        assertFalse(apk.exists()); assertEquals(0, verified)
    }
    @Test fun checksumMismatchDeletesPartialAndNeverChecksPackage() {
        try { run({ connection(ByteArray(bytes.size)) }); fail() } catch (_: IOException) {}
        assertFalse(part.exists()); assertFalse(apk.exists()); assertEquals(0, verified)
    }
    @Test fun cancelDeletesPartialAndNeverHandsOffToInstaller() {
        var checks = 0
        try { run({ connection(bytes) }, { if (++checks > 2) throw UpdateDownloadCancelled() }); fail() } catch (_: UpdateDownloadCancelled) {}
        assertFalse(part.exists()); assertFalse(apk.exists()); assertEquals(0, verified)
    }
    @Test fun alreadyVerifiedApkIsRecheckedWithoutDownload() {
        apk.writeBytes(bytes); run({ fail("No request needed"); connection(bytes) }); assertEquals(1, verified)
    }
    @Test fun packageVerificationFailureCannotFinalizeApk() {
        try {
            verifiedUpdateDownload(part, apk, release, 1024, { connection(bytes) }, {}, {}, { throw IOException("Wrong signer") })
            fail()
        } catch (_: IOException) {}
        assertFalse(part.exists()); assertFalse(apk.exists())
    }
    @Test fun boundedStopPreservesPartialForExplicitResume() {
        part.writeBytes(bytes.copyOfRange(0, 5))
        try { run({ connection(bytes) }, { throw UpdateDownloadCancelled(false) }); fail() } catch (_: UpdateDownloadCancelled) {}
        assertEquals(5L, part.length()); assertFalse(apk.exists())
    }


    @Test fun replacedOfferIsReportedOnceWithoutRetrying() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val release = AppRelease(282, "282", "https://relay.example/apk", "0".repeat(64), 10L)
        var opens = 0
        try {
            verifiedUpdateDownload(File(dir, "p.apk"), File(dir, "a.apk"), release, 1024, { opens++; throw UpdateOfferReplaced() }, {}, {}, {})
            fail("expected UpdateOfferReplaced")
        } catch (_: UpdateOfferReplaced) { }
        assertEquals(1, opens)
    }
}
