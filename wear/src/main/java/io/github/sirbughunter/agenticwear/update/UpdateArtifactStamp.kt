package io.github.sirbughunter.agenticwear.update

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import org.json.JSONObject

internal data class UpdateArtifactStamp(val testerCapable: Boolean, val track: UpdateChannel)

/** Read bounded signed-APK contents; a manifest or filename is not capability proof. */
internal fun readUpdateArtifactStamp(apk: File): UpdateArtifactStamp = try {
    ZipFile(apk).use { zip ->
        val path = "assets/agentic-wear-update.json"
        if (zip.entries().asSequence().count { it.name == path } != 1) throw IOException("Missing or duplicate update capability stamp")
        val entry = zip.getEntry(path) ?: throw IOException("Missing update capability stamp")
        val stamp = zip.getInputStream(entry).use { stream ->
            val bytes = ByteArray(2_049)
            var count = 0
            while (count < bytes.size) {
                val read = stream.read(bytes, count, bytes.size - count)
                if (read < 0) break
                if (read == 0) throw IOException("Invalid update capability stamp")
                count += read
            }
            if (count > 2_048) throw IOException("Invalid update capability stamp")
            JSONObject(String(bytes, 0, count, Charsets.UTF_8))
        }
        val testerCapable = stamp.opt("testerCapable") as? Boolean ?: throw IOException("Invalid tester capability")
        val track = when (stamp.optString("track")) {
            "public" -> UpdateChannel.PUBLIC
            "private" -> UpdateChannel.PRIVATE
            else -> throw IOException("Invalid update track")
        }
        if (stamp.opt("schemaVersion") != 1) throw IOException("Invalid update capability schema")
        UpdateArtifactStamp(testerCapable, track)
    }
} catch (error: Exception) {
    throw IOException("Could not verify this update. Download it again or check for a newer version.", error)
}
