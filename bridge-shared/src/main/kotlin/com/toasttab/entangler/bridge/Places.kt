package com.toasttab.entangler.bridge

import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Storage for a value shared across requests. [key] identifies the inputs used to build it. */
open class Place(
    val key: String
) {
    internal val users = AtomicInteger()

    @Volatile
    internal var usedAt: Instant = Instant.EPOCH

    @Volatile
    internal var dropped = false
}

/**
 * A cache of places indexed by key. When the cache exceeds its limit, it disposes of idle places in order of least recent use.
 *
 * Both acquiring a place and removing it happen inside the map's `compute` call for that key. Once an idle place is removed, no
 * caller can acquire it again.
 *
 * @param clock the clock used to timestamp each use of a place
 * @param dispose releases a place's resources exactly once, after the place has been removed and its last user has left.
 */
class Places<P : Place>(
    private val clock: InstantSource,
    private val dispose: (P) -> Unit
) : AutoCloseable {
    private val places = ConcurrentHashMap<String, P>()

    /** Returns the place for [key], calling [create] if it doesn't exist. Call [leave] when finished with it. */
    fun enter(key: String, create: () -> P): P =
        places.compute(key) { _, place ->
            (place ?: create()).also {
                it.users.incrementAndGet()
                it.usedAt = clock.instant()
            }
        }!!

    /** Ends one use of [place]. If the cache exceeds [limit], disposes of idle places in order of least recent use. */
    fun leave(place: P, limit: Int) {
        place.usedAt = clock.instant()
        if (place.users.decrementAndGet() == 0 && place.dropped) {
            dispose(place)
        }
        val excess = places.size - limit
        if (excess > 0) {
            unused().take(excess).forEach { evict(it.place) }
        }
    }

    /** Removes [place] so the next [enter] for its key creates a new place. The old place is disposed of when its last user leaves. */
    fun drop(place: P) {
        place.dropped = true
        places.remove(place.key, place)
    }

    /**
     * Disposes of places that have been idle for more than [idle]. If more than [keep] places remain, disposes of the
     * least recently used idle places first. Returns the number of places disposed of.
     */
    fun trim(idle: Duration, keep: Int): Int {
        val time = clock.instant()
        val unused = unused()
        val expired = unused.filter { Duration.between(it.usedAt, time) > idle }
        val excess = places.size - expired.size - keep
        return (expired + (unused - expired.toSet()).take(excess.coerceAtLeast(0))).count { evict(it.place) }
    }

    fun all(): Collection<P> =
        places.values

    override fun close() {
        places.values.toList().forEach { place ->
            if (places.remove(place.key, place)) {
                dispose(place)
            }
        }
    }

    /** Read each timestamp once before sorting. Concurrent updates can otherwise make comparisons inconsistent. */
    private fun unused(): List<Unused<P>> =
        places.values.filter { it.users.get() == 0 }.map { Unused(it, it.usedAt) }.sortedBy { it.usedAt }

    private fun evict(place: P): Boolean {
        var evicted = false
        places.computeIfPresent(place.key) { _, current ->
            evicted = current === place && place.users.get() == 0
            current.takeUnless { evicted }
        }
        if (evicted) {
            dispose(place)
        }
        return evicted
    }

    private class Unused<P>(
        val place: P,
        val usedAt: Instant
    )
}
