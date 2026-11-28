package io.github.sirbughunter.agenticwear.data

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EditModelStatusTest {
    @After fun reset() = EditModelStatus.clear()

    private fun notice(kind: String) = JSONObject().put("version", 1).put("kind", kind).put("requestId", "r1")

    @Test fun preparingShowsUntilReadyAndKeepsItsFirstStart() {
        assertTrue(EditModelStatus.receive(notice("draft.model.preparing"), now = { 1_000L }))
        assertTrue(EditModelStatus.receive(notice("draft.model.preparing"), now = { 3_000L }))
        assertEquals(EditStageState(EditStage.PREPARING, 1_000L), EditModelStatus.stage.value)
        assertTrue(showsEditStage(EditModelStatus.stage.value, 5_000))
        assertTrue(EditModelStatus.receive(notice("draft.model.ready"), now = { 6_000L }))
        assertNull(EditModelStatus.stage.value)
    }

    @Test fun editingFollowsPreparingAndALateReadyDoesNotEndIt() {
        EditModelStatus.receive(notice("draft.model.preparing"), now = { 1_000L })
        assertTrue(EditModelStatus.receive(notice("draft.model.editing"), now = { 4_000L }))
        assertEquals(EditStageState(EditStage.EDITING, 4_000L), EditModelStatus.stage.value)
        EditModelStatus.receive(notice("draft.model.ready"), now = { 4_100L })
        assertEquals(EditStage.EDITING, EditModelStatus.stage.value?.stage)
        EditModelStatus.clear()
        assertNull(EditModelStatus.stage.value)
    }

    @Test fun aLostReadyNeverLeavesTheNoticeUpAndAStaleStartIsReplaced() {
        EditModelStatus.receive(notice("draft.model.preparing"), now = { 1_000L })
        assertFalse(showsEditStage(EditModelStatus.stage.value, 1_000 + EDIT_MODEL_NOTICE_MAX_MILLIS + 1))
        EditModelStatus.receive(notice("draft.model.preparing"), now = { 600_000L })
        assertEquals(600_000L, EditModelStatus.stage.value?.sinceMillis)
    }

    @Test fun otherKindsAndVersionsAreNotNotices() {
        assertFalse(EditModelStatus.receive(notice("transcription.ready")))
        assertFalse(EditModelStatus.receive(JSONObject().put("version", 2).put("kind", "draft.model.preparing")))
        assertNull(EditModelStatus.stage.value)
        assertFalse(showsEditStage(null, 1_000))
    }
}
