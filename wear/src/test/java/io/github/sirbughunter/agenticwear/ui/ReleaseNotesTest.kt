package io.github.sirbughunter.agenticwear.ui

import io.github.sirbughunter.agenticwear.BuildConfig
import io.github.sirbughunter.agenticwear.update.AppRelease
import io.github.sirbughunter.agenticwear.update.UpdateBuildNotes
import io.github.sirbughunter.agenticwear.update.UpdateNote
import io.github.sirbughunter.agenticwear.update.UpdateStage
import io.github.sirbughunter.agenticwear.update.UpdateUiState
import io.github.sirbughunter.agenticwear.update.encodeUpdateNotes
import io.github.sirbughunter.agenticwear.update.parseUpdateNotes
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Builds from here on must describe themselves before they can be released. */
private const val FIRST_NOTED_BUILD = 415
/** The notes travel to the relay in one request header, so their encoded size is bounded. */
private const val MAX_EXPORT_BYTES = 6_000

class ReleaseNotesTest {
    /** The release script puts this file's notes into the update manifest. */
    @Test fun theBuildBeingReleasedHasItsNotesAndTheyTravelWithItsUpdate() {
        val build = BuildConfig.VERSION_CODE
        var notes = releaseNotesForUpdate(build, BuildConfig.OWNER_CHANGELOG_INCLUDED)
        if (BuildConfig.OWNER_CHANGELOG_INCLUDED && build >= FIRST_NOTED_BUILD)
            assertEquals("Add build $build to TesterChangelog.kt before releasing it", build, notes.firstOrNull()?.build)
        while (notes.size > 1 && encodeUpdateNotes(notes).toString().toByteArray().size > MAX_EXPORT_BYTES) notes = notes.dropLast(1)
        val encoded = encodeUpdateNotes(notes).toString()
        assertTrue(encoded.toByteArray().size <= MAX_EXPORT_BYTES)
        assertEquals(notes, parseUpdateNotes(JSONArray(encoded), build))
        File("build").mkdirs()
        File("build/release-notes.json").writeText(encoded)
    }

    @Test fun publicNotesComeFromThePublicBetaHistory() {
        assertEquals(listOf(404, 399, 394), releaseNotesForUpdate(404, owner = false).map { it.build })
        assertEquals(listOf(399, 394), releaseNotesForUpdate(403, owner = false).map { it.build })
    }

    @Test fun malformedOrFutureNotesAreLeftOutWithoutBlockingTheUpdate() {
        val source = JSONArray("""[
            {"build": 12, "items": [{"kind": "COOL", "title": "From the future", "detail": "Newer than the offer."}]},
            {"build": 9, "items": [{"kind": "odd", "title": " Kept ", "detail": "Shown."}, {"title": "", "detail": "x"},
                {"title": "No detail"}, {"title": 5, "detail": "x"}, "text", {"title": "Kept", "detail": "Again."}]},
            {"build": 10, "items": []}, {"build": 11, "items": [{"title": "Newer", "detail": "First.", "kind": "BIG"}]}, 7
        ]""")
        assertEquals(listOf(UpdateBuildNotes(11, listOf(UpdateNote("BIG", "Newer", "First."))),
            UpdateBuildNotes(9, listOf(UpdateNote("POLISH", "Kept", "Shown.")))), parseUpdateNotes(source, 11))
        assertTrue(parseUpdateNotes(null, 11).isEmpty())
    }

    @Test fun onlyBuildsNewerThanTheInstalledOneAreOfferedAndTheStatusSaysWhereYouStand() {
        val notes = listOf(11, 10, 9).map { UpdateBuildNotes(it, listOf(UpdateNote("COOL", "Change $it", "Detail."))) }
        val release = AppRelease(11, "2.0-private", "https://example.invalid/app.apk", "0".repeat(64), 1, notes = notes)
        val offered = UpdateUiState(enabled = true, stage = UpdateStage.AVAILABLE, release = release)
        assertEquals(listOf(11, 10), pendingReleases(offered, 9).map { it.buildCode })
        assertEquals("Build 11", pendingReleases(offered, 9).first().label)
        assertTrue(pendingReleases(offered, 11).isEmpty())
        assertEquals("Build 11 is available", updateStatusLine(offered))
        assertEquals("You’re on the newest build", updateStatusLine(UpdateUiState(enabled = true, stage = UpdateStage.CURRENT)))
        assertNull(updateStatusLine(UpdateUiState()))
    }
}
