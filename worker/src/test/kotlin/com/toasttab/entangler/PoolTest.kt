package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Pool
import com.toasttab.entangler.engine.SPECULATIVE
import com.toasttab.entangler.engine.URGENT
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val WAIT_SECONDS = 20L

private fun pool(threads: Int): Pool =
    Pool("test", threads) { _, failure -> throw failure }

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

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(overlaps.get()).isEqualTo(0)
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

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun `urgent jobs run before speculative jobs queued earlier`() {
        val pool = pool(1)
        val order = CopyOnWriteArrayList<String>()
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

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(order).containsExactly("urgent", "first", "second").inOrder()
    }

    @Test
    fun `a promoted job runs ahead of earlier jobs`() {
        val pool = pool(1)
        val order = CopyOnWriteArrayList<String>()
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

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(order).containsExactly("second", "first").inOrder()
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

        assertThat(behind.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        gate.countDown()
        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun `urgent jobs pass queued speculative jobs in the same lane`() {
        val pool = pool(1)
        val order = CopyOnWriteArrayList<String>()
        val gate = CountDownLatch(1)
        val done = CountDownLatch(2)
        pool.submit(URGENT, null) { gate.await(WAIT_SECONDS, TimeUnit.SECONDS) }

        listOf("speculative" to SPECULATIVE, "urgent" to URGENT).forEach { (name, priority) ->
            pool.submit(priority, "lane") {
                order += name
                done.countDown()
            }
        }
        gate.countDown()

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(order).containsExactly("urgent", "speculative").inOrder()
    }

    @Test
    fun `a promoted job runs first among jobs waiting in its lane`() {
        val pool = pool(2)
        val order = CopyOnWriteArrayList<String>()
        val gate = CountDownLatch(1)
        val done = CountDownLatch(3)
        pool.submit(URGENT, "lane") { gate.await(WAIT_SECONDS, TimeUnit.SECONDS) }
        val jobs =
            listOf("first", "second", "third").map { name ->
                pool.submit(SPECULATIVE, "lane") {
                    order += name
                    done.countDown()
                }
            }

        pool.promote(jobs[2], URGENT)
        gate.countDown()

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(order).containsExactly("third", "first", "second").inOrder()
    }

    @Test
    fun `backlog includes jobs waiting for a thread or a lane`() {
        val pool = pool(1)
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val done = CountDownLatch(4)
        pool.submit(URGENT, "lane") {
            started.countDown()
            gate.await(WAIT_SECONDS, TimeUnit.SECONDS)
            done.countDown()
        }
        assertThat(started.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()

        repeat(2) { pool.submit(URGENT, "lane") { done.countDown() } }
        pool.submit(URGENT, null) { done.countDown() }

        assertThat(pool.backlog()).isEqualTo(3)
        gate.countDown()
        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(pool.backlog()).isEqualTo(0)
    }
}
