package io.github.sirbughunter.agenticwear.update

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

class UpdateArtifactStampTest {
    private fun apk(encoded: String?, check: (File) -> Unit) {
        val path = Files.createTempFile("aw-capability-", ".zip").toFile()
        try {
            ZipOutputStream(path.outputStream()).use { zip ->
                if (encoded != null) {
                    zip.putNextEntry(ZipEntry("assets/agentic-wear-update.json"))
                    zip.write(encoded.toByteArray()); zip.closeEntry()
                }
            }
            check(path)
        } finally { path.delete() }
    }

    @Test fun readsActualPublicAndBothTesterArtifactStamps() {
        for (track in UpdateChannel.entries) apk("""{"schemaVersion":1,"testerCapable":true,"track":"${track.name.lowercase()}"}""") {
            assertEquals(UpdateArtifactStamp(true, track), readUpdateArtifactStamp(it))
        }
        apk("""{"schemaVersion":1,"testerCapable":false,"track":"public"}""") {
            val stamp = readUpdateArtifactStamp(it)
            assertFalse(UpdateDistributionPolicy(true).acceptsArtifact(stamp.testerCapable, stamp.track, false))
        }
    }

    @Test fun refusesMissingOversizedMalformedAndStringValuedClaims() {
        for (encoded in listOf(null, " ".repeat(2_049), "{}", """{"schemaVersion":"1","testerCapable":true,"track":"public"}""",
            """{"schemaVersion":1,"testerCapable":"true","track":"public"}""", """{"schemaVersion":1,"testerCapable":true,"track":"other"}"""))
            apk(encoded) { assertThrows(IOException::class.java) { readUpdateArtifactStamp(it) } }
    }
}
