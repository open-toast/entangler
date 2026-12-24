package com.toasttab.entangler

import com.toasttab.entangler.engine.Pool
import com.toasttab.entangler.engine.SPECULATIVE
import com.toasttab.entangler.engine.URGENT
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val WAIT_SECONDS = 20L

private fun pool(threads: Int): Pool =
    Pool("test", threads) { _, failure -> throw failure }

private fun runTogether(pool: Pool, count: Int, body: () -> Unit) {
    val together = CountDownLatch(count)
    val done = CountDownLatch(count)
    repeat(count) {
        pool.submit(URGENT, null) {
            body()
            together.countDown()
            if (together.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                done.countDown()
            }
        }
    }
    assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS))
}

private fun awaitIdle(pool: Pool, threads: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
    while (pool.idle() != threads) {
        check(System.nanoTime() < deadline) { "pool threads did not go idle" }
        Thread.onSpinWait()
    }
}

class PoolTest {
    @Test
    fun `jobs in the same lane never overlap`() {
        val pool = pool(8)
        val running = ConcurrentHashMap<String, AtomicInteger>()
        val overlaps = AtomicInteger()
        val done = CountDownLatch(400)

        repeat(400) { index ->
            val lane = "lane-${index % 4}"
            pool.submit(URGENT, lane) {
                val inLane = running.computeIfAbsent(lane) { AtomicInteger() }
                if (inLane.incrementAndGet() > 1) {
                    overlaps.incrementAndGet()
                }
                Thread.onSpinWait()
                inLane.decrementAndGet()
                done.countDown()
            }
        }

        assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(0, overlaps.get())
    }

    @Test
    fun `jobs in different lanes run concurrently`() {
        val pool = pool(4)
        val together = CountDownLatch(4)
        val done = CountDownLatch(4)

        repeat(4) { index ->
            pool.submit(URGENT, "lane-$index") {
                together.countDown()
                if (together.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    done.countDown()
                }
            }
        }

        assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS))
    }

    @Test
    fun `urgent jobs run before speculative jobs queued earlier`() {
        val pool = pool(1)
        val order = Collections.synchronizedList(ArrayList<String>())
        val gate = CountDownLatch(1)
        val done = CountDownLatch(3)
        pool.submit(URGENT, null) { gate.await(WAIT_SECONDS, TimeUnit.SECONDS) }

        listOf("first" to SPECULATIVE, "second" to SPECULATIVE, "urgent" to URGENT).forEach { (name, priority) ->
            pool.submit(priority, null) {
                order += name
                done.countDown()
            }
        }
        gate.countDown()

        assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(listOf("urgent", "first", "second"), order)
    }

    @Test
    fun `a promoted job runs ahead of earlier jobs`() {
        val pool = pool(1)
        val order = Collections.synchronizedList(ArrayList<String>())
        val gate = CountDownLatch(1)
        val done = CountDownLatch(2)
        pool.submit(URGENT, null) { gate.await(WAIT_SECONDS, TimeUnit.SECONDS) }
        pool.submit(SPECULATIVE, null) {
            order += "first"
            done.countDown()
        }
        val second =
            pool.submit(SPECULATIVE, null) {
                order += "second"
                done.countDown()
            }

        pool.promote(second, URGENT)
        gate.countDown()

        assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS))
        assertEquals(listOf("second", "first"), order)
    }

    @Test
    fun `jobs can pass a job waiting for a busy lane`() {
        val pool = pool(2)
        val gate = CountDownLatch(1)
        val behind = CountDownLatch(1)
        val done = CountDownLatch(2)
        pool.submit(URGENT, "lane") {
            gate.await(WAIT_SECONDS, TimeUnit.SECONDS)
            done.countDown()
        }
        pool.submit(URGENT, "lane") { done.countDown() }

        pool.submit(URGENT, null) { behind.countDown() }

        assertTrue(behind.await(WAIT_SECONDS, TimeUnit.SECONDS))
        gate.countDown()
        assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS))
    }

    @Test
    fun `jobs submitted one at a time reuse the same thread`() {
        val pool = pool(6)
        val used = ConcurrentHashMap.newKeySet<Thread>()

        repeat(50) {
            awaitIdle(pool, 6)
            runTogether(pool, 1) { used += Thread.currentThread() }
        }

        assertEquals(1, used.size)
    }

    @Test
    fun `repeated bursts reuse the same threads, one per job`() {
        val pool = pool(6)
        val used = ConcurrentHashMap.newKeySet<Thread>()

        repeat(50) {
            awaitIdle(pool, 6)
            runTogether(pool, 4) { used += Thread.currentThread() }
        }

        assertEquals(4, used.size)
    }
}
