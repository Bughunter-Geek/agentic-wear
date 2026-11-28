package io.github.sirbughunter.agenticwear.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PermissionPresentationTest {
    private fun PermissionPresentation.shown(): String =
        (listOfNotNull(badge, title) + blocks.map { block -> listOfNotNull(block.label, block.text).joinToString(" ") }).joinToString("\n")

    /** Verbatim: every non-blank source line (label words included) is still on screen. */
    private fun assertVerbatim(source: String, presentation: PermissionPresentation) {
        val shown = presentation.shown()
        source.lines().map { it.trim().removeSuffix(":") }.filter { it.isNotEmpty() }.forEach { line ->
            val words = line.split(Regex("\\s+")).filter { it.isNotBlank() }.map { it.removeSuffix(":") }
            assertTrue("missing: $line", words.all { it in shown })
        }
    }

    @Test fun commandApprovalBecomesTitleCodePathReasonAndScope() {
        val text = "Allow this command once?\nCommand:\nnpm test -- --watch=false\n\nrm -rf build\nDirectory:\n/Users/me/app\n" +
            "Reason: Run the tests\nScope: this exact command in this turn only. No session or future permission."
        val p = parsePermissionText(text)
        assertEquals("Allow this command once?", p.title)
        assertEquals(PermissionBlock(PermissionBlockKind.Code, "npm test -- --watch=false\n\nrm -rf build", "Command"), p.blocks[0])
        assertEquals(PermissionBlock(PermissionBlockKind.Path, "/Users/me/app", "Directory"), p.blocks[1])
        assertEquals(PermissionBlock(PermissionBlockKind.Text, "Run the tests", "Reason"), p.blocks[2])
        assertEquals(PermissionBlockKind.Note, p.blocks[3].kind)
        assertVerbatim(text, p)
    }

    @Test fun mcpToolApprovalKeepsParametersAsCode() {
        val text = "Allow GitHub to create an issue?\n\nAllow this request once. No session or permanent grant.\n\nParameters:\n{\n  \"title\": \"Bug\"\n}"
        val p = parsePermissionText(text)
        assertEquals("Allow GitHub to create an issue?", p.title)
        assertEquals(PermissionBlockKind.Text, p.blocks[0].kind)
        assertEquals(PermissionBlock(PermissionBlockKind.Code, "{\n  \"title\": \"Bug\"\n}", "Parameters"), p.blocks[1])
        assertVerbatim(text, p)
    }

    @Test fun computerUseApprovalHasBadgeTitleAndApplication() {
        val text = "Elevated risk\n\nAllow ChatGPT to use Safari?\n\nApplication: com.apple.Safari\n\n" +
            "Allow access to this app for this conversation, including later actions. This is not a one-action approval. No permanent access.\n\n" +
            "Computer Use may take screenshots of this app's contents while working.\n\nBrowse the docs"
        val p = parsePermissionText(text)
        assertEquals("Elevated risk", p.badge)
        assertEquals("Allow ChatGPT to use Safari?", p.title)
        assertEquals(PermissionBlock(PermissionBlockKind.Path, "com.apple.Safari", "Application"), p.blocks[0])
        assertEquals(4, p.blocks.size)
        assertVerbatim(text, p)
    }

    // The bridge's T3 Codex cards (bridge/src/t3-approval.ts). Keep these strings identical to its output.
    @Test fun t3CodexCommandCardShowsTitleCommandAndScope() {
        val text = "Allow this command once?\nCommand:\n/bin/zsh -lc \"rg -n 'permission' bridge/src | head -20\"\nScope: this exact command only. No session or future permission."
        val p = parsePermissionText(text)
        assertEquals("Allow this command once?", p.title)
        assertEquals(PermissionBlock(PermissionBlockKind.Code, "/bin/zsh -lc \"rg -n 'permission' bridge/src | head -20\"", "Command"), p.blocks[0])
        assertEquals(PermissionBlockKind.Note, p.blocks[1].kind)
        assertEquals(2, p.blocks.size)
        assertVerbatim(text, p)
    }

    @Test fun t3CodexAppAccessCardShowsTitleApplicationSourceAndScope() {
        val text = "Allow Computer Use to use \"Google Chrome\"?\n\nApplication: com.google.Chrome\n\nRequested by: cua_repl\n\nScope: this request only. No session or future permission."
        val p = parsePermissionText(text)
        assertEquals("Allow Computer Use to use \"Google Chrome\"?", p.title)
        assertEquals(PermissionBlock(PermissionBlockKind.Path, "com.google.Chrome", "Application"), p.blocks[0])
        assertEquals(PermissionBlock(PermissionBlockKind.Text, "Requested by: cua_repl"), p.blocks[1])
        assertEquals(PermissionBlockKind.Note, p.blocks[2].kind)
        assertEquals(3, p.blocks.size)
        assertVerbatim(text, p)
    }

    /** Why the bridge refuses a card whose command contains a label-like line: the Watch would end the code block there. */
    @Test fun aLabelLikeLineInsideACommandEndsItsCodeBlock() {
        val text = "Allow this command once?\nCommand:\necho hi\nScope: read only\nScope: this exact command only. No session or future permission."
        val p = parsePermissionText(text)
        assertEquals(PermissionBlock(PermissionBlockKind.Code, "echo hi", "Command"), p.blocks[0])
        assertEquals(2, p.blocks.count { it.kind == PermissionBlockKind.Note })
    }

    @Test fun unknownTextStaysOnePlainParagraph() {
        val text = "Codex needs your input. Open this same chat on your computer to review and answer."
        val p = parsePermissionText(text)
        assertNull(p.badge)
        assertNull(p.title)
        assertEquals(listOf(PermissionBlock(PermissionBlockKind.Text, text)), p.blocks)
    }
}
