package com.smithofbits.voxsmith.app

/** Pure session-list merge and selection-restoration rules. */
internal object SessionPaging {
    fun <T> dedupe(items: List<T>, idOf: (T) -> String): List<T> {
        val seen = HashSet<String>(items.size)
        val result = ArrayList<T>(items.size)
        for (item in items) {
            if (seen.add(idOf(item))) result.add(item)
        }
        return result
    }

    fun <T> merge(existing: List<T>, incoming: List<T>, idOf: (T) -> String): List<T> {
        val seen = HashSet<String>(existing.size + incoming.size)
        val result = ArrayList<T>(existing.size + incoming.size)
        for (item in existing) {
            if (seen.add(idOf(item))) result.add(item)
        }
        for (item in incoming) {
            if (seen.add(idOf(item))) result.add(item)
        }
        return result
    }

    fun <T> find(items: List<T>, id: String, idOf: (T) -> String): T? =
        items.firstOrNull { idOf(it) == id }

    /**
     * Keeps the user's current selection (refreshing it from [items] when present), or restores
     * the persisted selection id only while nothing is selected.
     */
    fun <T> resolveSelection(
        items: List<T>,
        currentSelected: T?,
        persistedSelectedId: String?,
        idOf: (T) -> String,
    ): T? {
        if (currentSelected != null) {
            return find(items, idOf(currentSelected), idOf) ?: currentSelected
        }
        if (persistedSelectedId != null) {
            return find(items, persistedSelectedId, idOf)
        }
        return null
    }

    /** Returns a usable next cursor, ignoring blank or repeating cursors to avoid paging loops. */
    fun nextCursor(next: String?, requestCursor: String?): String? {
        val cleaned = next?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        if (requestCursor != null && cleaned == requestCursor) return null
        return cleaned
    }
}
