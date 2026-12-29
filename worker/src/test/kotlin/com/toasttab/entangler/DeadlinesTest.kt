/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

private val LIMIT = Duration.ofMinutes(20)
private val STEP = Duration.ofSeconds(30)
private val SECOND = Duration.ofSeconds(1)

class DeadlinesTest {
    private val deadlines = FakeDeadlines()
    private val ran = AtomicInteger()
    private var holding = false
    private val quiet =
        Quiet(deadlines, LIMIT, deadlines::now) {
            if (!holding) {
                ran.incrementAndGet()
            }
        }
    private val trailing = Trailing(deadlines, LIMIT, STEP, deadlines::now) { ran.incrementAndGet() }

    @Test
    fun `runs once after the full quiet period`() {
        quiet.touch()

        deadlines.pass(LIMIT - SECOND)
        val early = ran.get()
        deadlines.pass(SECOND)
        deadlines.pass(LIMIT.multipliedBy(3))

        assertThat(early).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `each touch resets the quiet period without adding another deadline`() {
        quiet.touch()
        repeat(5) {
            deadlines.pass(LIMIT - SECOND)
            quiet.touch()
        }
        val waiting = deadlines.size
        deadlines.pass(LIMIT - SECOND)
        val early = ran.get()
        deadlines.pass(SECOND)

        assertThat(waiting).isEqualTo(1)
        assertThat(early).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
    }

    @Test
    fun `cancelling prevents a run until the next touch`() {
        quiet.touch()
        quiet.cancel()
        deadlines.pass(LIMIT)
        val cancelled = ran.get()

        quiet.touch()
        deadlines.pass(LIMIT)

        assertThat(cancelled).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
    }

    @Test
    fun `resuming a blocked task runs it immediately if the quiet period has elapsed`() {
        holding = true
        quiet.touch()
        deadlines.pass(LIMIT.multipliedBy(2))
        val held = deadlines.size

        holding = false
        quiet.resume()
        deadlines.pass(Duration.ZERO)

        assertThat(held).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
    }

    @Test
    fun `after another touch, resuming waits out the rest of the quiet period`() {
        holding = true
        quiet.touch()
        deadlines.pass(LIMIT)
        holding = false
        quiet.touch()
        deadlines.pass(SECOND)

        quiet.resume()
        deadlines.pass(LIMIT - SECOND.multipliedBy(2))
        val early = ran.get()
        deadlines.pass(SECOND)

        assertThat(early).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
    }

    @Test
    fun `runs within one step after the delay expires, never before`() {
        deadlines.pass(Duration.ofSeconds(7))
        trailing.note()

        deadlines.pass(LIMIT - SECOND)
        val early = ran.get()
        deadlines.pass(STEP + SECOND)

        assertThat(early).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(1)
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    fun `notes in one step share a run with at most one deadline per step of the delay`() {
        repeat(10) {
            trailing.note()
        }
        val shared = deadlines.size
        repeat(200) {
            deadlines.pass(Duration.ofSeconds(11))
            trailing.note()
        }

        assertThat(shared).isEqualTo(1)
        assertThat(deadlines.size).isAtMost((LIMIT.dividedBy(STEP) + 1).toInt())
        deadlines.pass(LIMIT + STEP)
        assertThat(deadlines.size).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `worker timers run tasks after their delay and skip cancelled tasks`() {
        val failures = mutableListOf<String>()
        val timers = Timers { what, _ -> failures += what }
        val done = CountDownLatch(1)
        val cancelled = timers.after(Duration.ofHours(1)) { ran.incrementAndGet() }
        cancelled.cancel()
        val waiting = timers.size

        timers.after(Duration.ofMillis(20)) { done.countDown() }
        done.await()

        assertThat(waiting).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(0)
        assertThat(failures).isEmpty()
    }

    @Test
    @Timeout(60)
    fun `worker timers run delayed tasks and report exceptions`() {
        val reported = CopyOnWriteArrayList<String>()
        val failed = CountDownLatch(1)
        val done = CountDownLatch(1)
        val timers =
            Timers { where, failure ->
                reported += "$where: ${failure.message}"
                failed.countDown()
            }

        timers.after(Duration.ZERO) { error("task broke") }
        timers.after(Duration.ZERO, done::countDown)
        failed.await()
        done.await()

        assertThat(reported).containsExactly("deadline: task broke")
    }

    @Test
    fun `cancelling a deadline removes the task without running it`() {
        val timers = Timers { _, failure -> throw failure }
        val waiting = timers.after(Duration.ofHours(1)) { ran.incrementAndGet() }
        val before = timers.size

        waiting.cancel()

        assertThat(before).isEqualTo(1)
        assertThat(timers.size).isEqualTo(0)
        assertThat(ran.get()).isEqualTo(0)
    }
}
