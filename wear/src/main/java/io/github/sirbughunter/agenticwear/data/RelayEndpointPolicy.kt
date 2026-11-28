package io.github.sirbughunter.agenticwear.data

/** Deliberately exact: custom origins, ports, paths and URL spellings are not migrations. */
internal class RelayEndpointPolicy(private val from: String, private val to: String) {
    fun existing(url: String): String =
        if (from.isNotEmpty() && to.isNotEmpty() && url == from) to else url
}

/** Caller serializes reads/writes and resets after replacing or clearing the stored URL. */
internal class RelayEndpointMigration(private val policy: RelayEndpointPolicy) {
    private var uncommitted: String? = null

    fun read(current: String, commitUrl: (String) -> Boolean): String {
        val target = uncommitted ?: policy.existing(current)
        if (target != current || uncommitted != null) {
            // SharedPreferences can update memory even when commit returns false. Keep retrying
            // persistence before exposing any migrated URL, including on cached pairing reads.
            uncommitted = target
            check(commitUrl(target)) { "Could not save relay endpoint migration" }
            uncommitted = null
        }
        return target
    }

    fun reset() { uncommitted = null }
}
