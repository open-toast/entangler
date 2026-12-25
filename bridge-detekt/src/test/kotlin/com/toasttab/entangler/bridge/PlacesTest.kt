package com.toasttab.entangler.bridge

import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class Counted(
    key: String
) : Place(key) {
    val holders = AtomicInteger()
    val disposals = AtomicInteger()
}

class PlacesTest {
    private val clock = AtomicLong()
    private val disposed = CopyOnWriteArrayList<String>()
    private val places = Places<Place>(clock::get) { disposed += it.key }

    private fun use(key: String, limit: Int): Place {
        clock.incrementAndGet()
        return places.enter(key) { Place(key) }.also { places.leave(it, limit) }
    }

    @Test
    fun `reuses the place for a key while within the limit`() {
        val first = use("a", 2)
        use("b", 2)

        assertSame(first, use("a", 2))
        assertEquals(emptyList(), disposed)
    }

    @Test
    fun `disposes the least recently used idle place over the limit`() {
        use("a", 2)
        use("b", 2)
        use("a", 2)
        use("c", 2)

        assertEquals(listOf("b"), disposed)
    }

    @Test
    fun `never disposes a place while it's in use`() {
        val held = places.enter("a") { Place("a") }
        use("b", 0)

        assertEquals(listOf("b"), disposed)
        places.leave(held, 0)
        assertEquals(listOf("b", "a"), disposed)
    }

    @Test
    fun `replaces a dropped place for the same key and disposes it when its last user leaves`() {
        val first = places.enter("a") { Place("a") }
        val second = places.enter("a") { Place("a") }
        places.drop(first)

        val next = places.enter("a") { Place("a") }
        places.leave(first, 2)
        assertEquals(emptyList(), disposed)
        places.leave(second, 2)

        assertSame(first, second)
        assertNotSame(first, next)
        assertEquals(listOf("a"), disposed)
    }

    @Test
    fun `trim disposes expired places first, then the least recently used until within the limit`() {
        use("a", 9)
        clock.set(3_000_000)
        use("b", 9)
        use("c", 9)
        use("d", 9)
        clock.set(5_000_000)

        val closed = places.trim(idleMillis = 3, keep = 2)

        assertEquals(2, closed)
        assertEquals(listOf("a", "b"), disposed)
    }

    @Test
    fun `close disposes every place`() {
        use("a", 9)
        use("b", 9)

        places.close()

        assertEquals(setOf("a", "b"), disposed.toSet())
        assertTrue(places.all().isEmpty())
    }

    @Test
    fun `under contention, disposes each removed place once and never while in use`() {
        val made = ConcurrentLinkedQueue<Counted>()
        val faults = AtomicInteger()
        val counted =
            Places<Counted>(System::nanoTime) { place ->
                if (place.holders.get() != 0 || place.disposals.incrementAndGet() != 1) {
                    faults.incrementAndGet()
                }
            }
        val threads = Executors.newFixedThreadPool(8)

        threads.invokeAll(
            List(8) { thread ->
                Callable {
                    repeat(5_000) { round ->
                        val key = "key-${(thread + round) % 6}"
                        val place = counted.enter(key) { Counted(key).also { made += it } }
                        place.holders.incrementAndGet()
                        if (place.disposals.get() != 0) {
                            faults.incrementAndGet()
                        }
                        place.holders.decrementAndGet()
                        counted.leave(place, 3)
                    }
                }
            }
        ).forEach { it.get() }
        threads.shutdown()

        assertEquals(0, faults.get())
        assertTrue(counted.all().size <= 3)
        assertEquals(made.size - counted.all().size, made.count { it.disposals.get() == 1 })
    }
}
