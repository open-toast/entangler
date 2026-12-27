package com.toasttab.entangler.engine

internal class Holders(
    private val limit: Int
) {
    data class Held(
        val analyzer: String,
        val environment: String
    )

    private val held = LinkedHashMap<String, MutableSet<Held>>(INITIAL_CAPACITY, LOAD_FACTOR, true)

    val size: Int
        @Synchronized get() = held.size

    @Volatile
    var displaced = 0
        private set

    @Synchronized
    fun hold(holder: String, analyzer: String, environments: List<String>): Set<Held> {
        held.getOrPut(holder) { mutableSetOf() } += environments.map { Held(analyzer, it) }
        val freed = mutableSetOf<Held>()
        while (held.size > limit) {
            freed += held.remove(held.keys.first()).orEmpty()
            displaced++
        }
        return unheld(freed)
    }

    @Synchronized
    fun release(holder: String): Set<Held> =
        unheld(held.remove(holder).orEmpty())

    private fun unheld(freed: Set<Held>): Set<Held> =
        if (freed.isEmpty()) freed else freed - held.values.flatten().toSet()
}

private const val INITIAL_CAPACITY = 16
private const val LOAD_FACTOR = 0.75f
