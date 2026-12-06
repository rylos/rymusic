package com.hans.aura.data

import java.util.concurrent.ConcurrentHashMap

/**
 * Session-scoped store for paginated library lists. Keeps the accumulated
 * pages + total alive while the user navigates away and back, so scroll
 * position and focus restoration work across full library depths.
 */
object PagedLibrary {
    data class Page(
        val items: List<JellyfinItem>,
        val total: Int,
        val requiresRefresh: Boolean = false,
        val nextStartIndex: Int = items.size
    )

    private val store = ConcurrentHashMap<String, Page>()

    fun get(key: String): Page? = store[k(key)]
    fun put(
        key: String,
        items: List<JellyfinItem>,
        total: Int,
        requiresRefresh: Boolean = false,
        nextStartIndex: Int = items.size
    ) {
        store[k(key)] = Page(items, total, requiresRefresh, nextStartIndex)
    }
    val size: Int get() = store.size
    fun clear() = store.clear()

    /** Same family eviction as LibraryCache.evictWhere, for the paged store. */
    fun evictWhere(predicate: (String) -> Boolean) {
        store.keys.filter(predicate).forEach { store.remove(it) }
    }

    /** Takes deleted items out of every page without moving the others or the next offset. */
    fun removeItems(ids: Set<String>) {
        store.keys.forEach { key ->
            store.computeIfPresent(key) { _, page ->
                val kept = page.items.filter { it.id !in ids }
                val gone = page.items.size - kept.size
                if (gone == 0) page
                else page.copy(items = kept, total = if (page.total == Int.MAX_VALUE) page.total else page.total - gone)
            }
        }
    }

    /** Paged lists are scoped to the library selection, same as LibraryCache. */
    private fun k(key: String): String = key + LibraryFilter.cacheSuffix()
}
