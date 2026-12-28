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

import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal fun interface Deadlines {
    fun after(delay: Duration, task: () -> Unit): Deadline
}

internal fun interface Deadline {
    fun cancel()
}

internal class Timers(
    private val onError: (String, Throwable) -> Unit
) : Deadlines {
    private val timer =
        ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("deadlines").factory()).apply {
            removeOnCancelPolicy = true
        }

    val size: Int
        get() = timer.queue.size

    override fun after(delay: Duration, task: () -> Unit): Deadline {
        val waiting = timer.schedule({ Thread.ofVirtual().name("deadline").start { run(task) } }, delay.toNanos(), TimeUnit.NANOSECONDS)
        return Deadline { waiting.cancel(false) }
    }

    private fun run(task: () -> Unit) {
        try {
            task()
        } catch (failure: Throwable) {
            onError("deadline", failure)
        }
    }
}

internal class Quiet(
    private val deadlines: Deadlines,
    private val limit: Duration,
    private val now: () -> Duration,
    private val task: () -> Unit
) {
    private var last = now()
    private var waiting: Deadline? = null

    @Synchronized
    fun touch() {
        last = now()
        resume()
    }

    @Synchronized
    fun resume() {
        if (waiting == null) {
            waiting = deadlines.after(maxOf(last + limit - now(), Duration.ZERO), ::due)
        }
    }

    @Synchronized
    fun cancel() {
        waiting?.cancel()
        waiting = null
    }

    private fun due() {
        synchronized(this) {
            waiting = null
            if (now() - last < limit) {
                resume()
                return
            }
        }
        task()
    }
}

internal class Trailing(
    private val deadlines: Deadlines,
    private val delay: Duration,
    private val step: Duration,
    private val now: () -> Duration,
    private val task: () -> Unit
) {
    private val waiting = ConcurrentHashMap.newKeySet<Long>()

    fun note() {
        val time = now()
        val slot = (time + delay).dividedBy(step) + 1
        if (waiting.add(slot)) {
            deadlines.after(step.multipliedBy(slot) - time) {
                waiting.remove(slot)
                task()
            }
        }
    }
}
