package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Pool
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
            pool.submit(lane) {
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
            pool.submit("lane-$index") {
                together.countDown()
                if (together.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                    done.countDown()
                }
            }
        }

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun `jobs waiting for a thread start in submission order`() {
        val pool = pool(1)
        val order = CopyOnWriteArrayList<String>()
        val gate = CountDownLatch(1)
        val done = CountDownLatch(3)
        pool.submit(null) { gate.await(WAIT_SECONDS, TimeUnit.SECONDS) }

        listOf("first" to null, "second" to "lane", "third" to null).forEach { (name, lane) ->
            pool.submit(lane) {
                order += name
                done.countDown()
            }
        }
        gate.countDown()

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(order).containsExactly("first", "second", "third").inOrder()
    }

    @Test
    fun `jobs can pass a job waiting for a busy lane`() {
        val pool = pool(2)
        val gate = CountDownLatch(1)
        val behind = CountDownLatch(1)
        val done = CountDownLatch(2)
        pool.submit("lane") {
            gate.await(WAIT_SECONDS, TimeUnit.SECONDS)
            done.countDown()
        }
        pool.submit("lane") { done.countDown() }

        pool.submit(null) { behind.countDown() }

        assertThat(behind.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        gate.countDown()
        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
    }

    @Test
    fun `jobs waiting for a lane run in submission order`() {
        val pool = pool(2)
        val order = CopyOnWriteArrayList<String>()
        val gate = CountDownLatch(1)
        val done = CountDownLatch(3)
        pool.submit("lane") { gate.await(WAIT_SECONDS, TimeUnit.SECONDS) }

        listOf("first", "second", "third").forEach { name ->
            pool.submit("lane") {
                order += name
                done.countDown()
            }
        }
        gate.countDown()

        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(order).containsExactly("first", "second", "third").inOrder()
    }

    @Test
    fun `backlog includes jobs waiting for a thread or a lane`() {
        val pool = pool(1)
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val done = CountDownLatch(4)
        pool.submit("lane") {
            started.countDown()
            gate.await(WAIT_SECONDS, TimeUnit.SECONDS)
            done.countDown()
        }
        assertThat(started.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()

        repeat(2) { pool.submit("lane") { done.countDown() } }
        pool.submit(null) { done.countDown() }

        assertThat(pool.backlog()).isEqualTo(3)
        gate.countDown()
        assertThat(done.await(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(pool.backlog()).isEqualTo(0)
    }
}
