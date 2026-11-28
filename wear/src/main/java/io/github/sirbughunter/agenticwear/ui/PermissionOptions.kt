package io.github.sirbughunter.agenticwear.ui

/** One permission choice as its provider names it. [mode] is the value T3 stores; [label] is what the user sees. */
internal data class PermissionOption(val mode: String, val label: String, val detail: String?)

/**
 * The permission choices a provider offers, in T3's order. Each driver has its own names:
 * Codex offers Ask for approval, Approve for me and Full access; Claude adds Auto-accept edits and Auto;
 * Antigravity keeps its native wording. The bridge only lists modes a driver really offers.
 */
internal fun permissionOptions(driver: String?, modes: List<String>): List<PermissionOption> = modes.map { mode ->
    when (driver) {
        "codex" -> when (mode) {
            "approval-required" -> PermissionOption(mode, "Ask for approval", null)
            "auto" -> PermissionOption(mode, "Approve for me", null)
            else -> PermissionOption(mode, "Full access", null)
        }
        "claudeAgent" -> when (mode) {
            "approval-required" -> PermissionOption(mode, "Ask for approval", null)
            "auto-accept-edits" -> PermissionOption(mode, "Auto-accept edits", "Auto-approve edits, ask before other actions.")
            "auto" -> PermissionOption(mode, "Auto", null)
            else -> PermissionOption(mode, "Full access", null)
        }
        "antigravity" -> when (mode) {
            "approval-required" -> PermissionOption(mode, "Ask for approval", "Native default: ask before commands")
            "auto-accept-edits" -> PermissionOption(mode, "Auto-accept edits", "Native auto_edit: edits allowed, commands may ask")
            "auto" -> PermissionOption(mode, "Auto", "Native auto: safe work allowed, commands may ask")
            else -> PermissionOption(mode, "Full access", "Native yolo: commands may run without asking")
        }
        else -> when (mode) {
            "approval-required" -> PermissionOption(mode, "Ask for approval", null)
            "auto-accept-edits" -> PermissionOption(mode, "Auto-accept edits", null)
            "auto" -> PermissionOption(mode, "Auto", null)
            else -> PermissionOption(mode, "Full access", null)
        }
    }
}
