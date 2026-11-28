package io.github.sirbughunter.agenticwear.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackGainPreferenceTest {
    private class SavedStore {
        var stored: Float? = null
        fun reopen() = PlaybackGainPreference({ stored }, { stored = it })
    }
    @Test fun newInstallUsesExistingDefaultWithoutWritingIt() {
        val disk = SavedStore()
        assertEquals(1f, disk.reopen().value, 0f)
        assertNull(disk.stored)
    }
    @Test fun newCallsAndRecreatedPreferenceOwnerRestoreLastChoice() {
        val disk = SavedStore(); val firstCall = disk.reopen()
        firstCall.value = 0.3f
        assertEquals(0.3f, disk.stored!!, 0f)
        val nextCall = disk.reopen()
        assertEquals(0.3f, nextCall.value, 0f)
        nextCall.value = 0.6f
        assertEquals(0.6f, disk.reopen().value, 0f)
    }
    @Test fun savedSilenceIsNotMistakenForMissingPreference() {
        val disk = SavedStore(); disk.reopen().value = 0f
        assertEquals(0f, disk.reopen().value, 0f)
    }
    @Test fun malformedControlsPreserveLastSavedLevel() {
        val disk = SavedStore(); val call = disk.reopen(); call.value = 0.2f
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            call.value = invalid
            assertEquals(0.2f, disk.reopen().value, 0f)
        }
    }
    @Test fun finiteValuesClampWithoutAmplifying() {
        val disk = SavedStore(); val call = disk.reopen()
        call.value = -1f; assertEquals(0f, disk.stored!!, 0f)
        call.value = 2f; assertEquals(1f, disk.stored!!, 0f)
        disk.stored = -3f; assertEquals(0f, disk.reopen().value, 0f)
        disk.stored = 3f; assertEquals(1f, disk.reopen().value, 0f)
    }
    @Test fun corruptedStoredNumbersFailQuietlyInsteadOfRestoringFullVolume() {
        val disk = SavedStore()
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            disk.stored = invalid
            assertEquals(0f, disk.reopen().value, 0f)
        }
    }
}
