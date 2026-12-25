package com.adagiostream.android.service.account

import com.adagiostream.android.model.Channel

/**
 * beads_adagio-fgnl: stored keys of M3U channels without a tvg-id move from the legacy ID, of `name|stream address`,
 * to the login-free one (channel-id-scheme.md, section 3). Pure functions of the stored keys and the loaded channels:
 * a rewritten key never matches a legacy one again, so a second run changes nothing. Unmapped keys stay as they are.
 */
internal object ChannelIdMigration {
    /**
     * `<account>:<legacy>` to `<account>:<new>` for the [loaded] channels (of accounts that are on and loaded some),
     * and a bare legacy ID to the bare new one when every channel with that legacy ID gives the same new one.
     */
    fun mapping(loaded: List<Channel>): Map<String, String> {
        val ids = LinkedHashMap<String, String>()
        val bare = LinkedHashMap<String, MutableSet<String>>()
        for (channel in loaded) {
            val legacy = channel.legacyId ?: continue
            val account = channel.accountId ?: continue
            ids["$account:$legacy"] = channel.id
            bare.getOrPut(legacy) { HashSet() } += channel.id.removePrefix("$account:")
        }
        bare.forEach { (legacy, sent) -> sent.singleOrNull()?.let { ids[legacy] = it } }
        return ids
    }

    /** [keys], each mapped one rewritten in place; see [collapse]. */
    fun rewrite(keys: List<String>, ids: Map<String, String>): List<String> {
        val rewritten = HashSet<String>()
        return collapse(keys.map { key -> ids[key]?.also(rewritten::add) ?: key }, rewritten) { it }
    }

    /**
     * Stored favourites (AccountManager.favoriteEntry): line 1, the ID, and line 4, the sent ID of the finder, which
     * finds the channel again when its account is added anew. The sent ID follows the entry's own ID, else the bare
     * mapping (an account that is gone). The rest, `old:N` entries too, as it is.
     */
    fun favorites(entries: List<String>, ids: Map<String, String>): List<String> {
        val rewritten = HashSet<String>()
        val updated = entries.map { entry ->
            val lines = entry.split('\n')
            val id = lines[0]
            val newId = ids[id]
            val newSent = lines.getOrNull(3)?.takeIf { lines.size >= 5 }?.let { sent ->
                val prefix = id.substringBefore(':') + ":"
                if (newId != null && sent == id.removePrefix(prefix)) newId.removePrefix(prefix) else ids[sent]
            }
            if (newId == null && newSent == null) return@map entry
            newId?.let(rewritten::add)
            lines.toMutableList().apply {
                if (newId != null) set(0, newId)
                if (newSent != null) set(3, newSent)
            }.joinToString("\n")
        }
        return collapse(updated, rewritten) { it.substringBefore('\n') }
    }

    /** A [rewritten] key already there collapses into its first occurrence: the only way an entry goes. */
    private fun <T> collapse(items: List<T>, rewritten: Set<String>, key: (T) -> String): List<T> {
        if (rewritten.isEmpty()) return items
        val seen = HashSet<String>()
        return items.filter { key(it) !in rewritten || seen.add(key(it)) }
    }
}
