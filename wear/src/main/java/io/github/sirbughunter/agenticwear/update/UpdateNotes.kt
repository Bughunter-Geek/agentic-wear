package io.github.sirbughunter.agenticwear.update

import org.json.JSONArray
import org.json.JSONObject

/** One change in an offered build, as its update manifest describes it. [kind] is BIG, COOL or POLISH. */
data class UpdateNote(val kind: String, val title: String, val detail: String)

/** What one build changed. A manifest lists the newest builds first. */
data class UpdateBuildNotes(val build: Int, val items: List<UpdateNote>)

internal const val MAX_NOTE_BUILDS = 12
internal const val MAX_NOTE_ITEMS = 12
private const val MAX_NOTE_TITLE = 80
private const val MAX_NOTE_DETAIL = 300
private val NOTE_KINDS = setOf("BIG", "COOL", "POLISH")

/** Notes are only shown, so anything malformed or newer than the offer is left out and never blocks an update. */
internal fun parseUpdateNotes(source: JSONArray?, offered: Int): List<UpdateBuildNotes> {
    if (source == null) return emptyList()
    return (0 until minOf(source.length(), MAX_NOTE_BUILDS * 2)).mapNotNull { index ->
        val release = source.optJSONObject(index) ?: return@mapNotNull null
        val build = release.optInt("build", -1)
        val rows = release.optJSONArray("items")
        if (build !in 1..offered || rows == null) return@mapNotNull null
        val items = (0 until minOf(rows.length(), MAX_NOTE_ITEMS)).mapNotNull { row ->
            val item = rows.optJSONObject(row) ?: return@mapNotNull null
            val title = (item.opt("title") as? String)?.trim().orEmpty()
            val detail = (item.opt("detail") as? String)?.trim().orEmpty()
            if (title.length !in 1..MAX_NOTE_TITLE || detail.length !in 1..MAX_NOTE_DETAIL) null
            else UpdateNote(item.optString("kind").takeIf { it in NOTE_KINDS } ?: "POLISH", title, detail)
        }.distinctBy { it.title }
        if (items.isEmpty()) null else UpdateBuildNotes(build, items)
    }.sortedByDescending { it.build }.distinctBy { it.build }.take(MAX_NOTE_BUILDS)
}

internal fun encodeUpdateNotes(notes: List<UpdateBuildNotes>): JSONArray = JSONArray().apply {
    notes.forEach { release ->
        put(JSONObject().put("build", release.build).put("items", JSONArray().apply {
            release.items.forEach { put(JSONObject().put("kind", it.kind).put("title", it.title).put("detail", it.detail)) }
        }))
    }
}
