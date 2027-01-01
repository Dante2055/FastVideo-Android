package com.jinbit.fastvideo.ui

/**
 * The selectable scope is the filtered data set, not the on-screen ViewHolders.
 * A refresh can shrink the selection but never adds newly arrived rows to it.
 */
internal class ListSelection<T : Any>(private val keyOf: (T) -> String) {
    private var visible: Map<String, T> = emptyMap()
    private val keys = linkedSetOf<String>()
    var active = false
        private set

    val hasItems get() = visible.isNotEmpty()
    val allSelected get() = hasItems && keys.size == visible.size
    val selected get() = keys.mapNotNull(visible::get)
    operator fun contains(key: String) = key in keys

    fun begin(first: String, items: List<T>): Boolean {
        if (active) return false
        val scope = items.associateBy(keyOf)
        if (first !in scope) return false
        visible = scope
        keys.add(first)
        active = true
        return true
    }

    fun update(items: List<T>) {
        if (!active) return
        visible = items.associateBy(keyOf)
        keys.retainAll(visible.keys)
    }

    fun toggle(key: String) {
        if (key in visible && !keys.add(key)) keys.remove(key)
    }

    fun toggleAll() {
        if (allSelected) keys.clear() else keys.addAll(visible.keys)
    }

    fun invert() = visible.keys.forEach(::toggle)

    /** Never retarget a confirmation to a different item after a reorder or a refresh. */
    fun stillSelected(snapshot: List<T>, sameItem: (T, T) -> Boolean): Boolean =
        active && snapshot.isNotEmpty() && snapshot.size == keys.size && snapshot.all { old ->
            val key = keyOf(old)
            val latest = visible[key]
            key in keys && latest != null && sameItem(old, latest)
        }

    fun clear() {
        keys.clear()
        visible = emptyMap()
        active = false
    }
}
