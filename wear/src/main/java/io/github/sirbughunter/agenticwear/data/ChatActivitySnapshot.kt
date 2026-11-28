package io.github.sirbughunter.agenticwear.data

/** Persisted Watch activity, independent of the host's session inventory and connection. */
data class ChatActivitySnapshot(
    val lastOpened: Map<String, Long> = emptyMap(),
    val interactions: List<ChatInteraction> = emptyList(),
)
