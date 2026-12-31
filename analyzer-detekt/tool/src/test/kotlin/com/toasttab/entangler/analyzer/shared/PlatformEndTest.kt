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

package com.toasttab.entangler.analyzer.shared

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CountDownLatch

private val LONG = Duration.ofMinutes(1)

private class Stopping(
    private val waiting: CountDownLatch
) {
    @Suppress("unused")
    private fun shutdownAppScheduledExecutorService() {
        waiting.countDown()
    }
}

private class Failing {
    @Suppress("unused")
    private fun shutdownAppScheduledExecutorService(): Unit =
        error("already shut down")
}

class PlatformEndTest {
    @Test
    fun `reports no leftovers once the scheduler shuts down and its threads exit`() {
        val waiting = CountDownLatch(1)
        val thread = Thread.ofPlatform().start(waiting::await)

        val left = PlatformEnd.end(Stopping(waiting), listOf(thread), LONG)

        assertThat(left).isNull()
        assertThat(thread.isAlive).isFalse()
    }

    @Test
    fun `interrupts scheduler threads and reports the missing platform shutdown method`() {
        val thread = Thread.ofPlatform().start { val _ = runCatching { CountDownLatch(1).await() } }

        val left = PlatformEnd.end(Any(), listOf(thread), LONG)

        assertThat(left).isEqualTo("no shutdownAppScheduledExecutorService in java.lang.Object")
        assertThat(thread.isAlive).isFalse()
    }

    @Test
    fun `reports both a scheduler shutdown failure and a thread that outlives the timeout`() {
        val released = CountDownLatch(1)
        val thread =
            Thread.ofPlatform().name("outlasting").start {
                while (released.count > 0) {
                    val _ = runCatching { released.await() }
                }
            }

        val left = PlatformEnd.end(Failing(), listOf(thread), Duration.ofMillis(1))
        released.countDown()

        assertThat(left).isEqualTo("java.lang.IllegalStateException: already shut down, and its threads still run: outlasting")
    }
}
