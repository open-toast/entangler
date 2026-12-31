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

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

internal class Stalling {
    private val hashed = AtomicInteger()
    private val released = CountDownLatch(1)

    @Volatile
    private var thread: Thread? = null

    @Volatile
    private var place = 0

    val held = CompletableFuture<Unit>()

    fun hold(place: Int) {
        hashed.set(0)
        this.place = place
        thread = Thread.currentThread()
    }

    fun pass() {
        thread = null
    }

    fun release() {
        released.countDown()
    }

    override fun equals(other: Any?): Boolean =
        other === this

    override fun hashCode(): Int {
        if (Thread.currentThread() === thread && hashed.incrementAndGet() == place) {
            held.complete(Unit)
            released.await()
        }
        return 0
    }
}

internal fun stalled(read: Boolean, ask: (Stalling, () -> Int) -> Int): List<List<Int>> {
    val seen = mutableListOf<List<Int>>()
    while (true) {
        val place = seen.size + 1
        val key = Stalling()
        val reads = AtomicInteger()
        val reading = {
            key.pass()
            reads.incrementAndGet().also {
                if (read) {
                    key.hold(place)
                }
            }
        }
        val first =
            CompletableFuture.supplyAsync {
                if (!read) {
                    key.hold(place)
                }
                ask(key, reading)
            }
        CompletableFuture.anyOf(first, key.held).join()
        if (!key.held.isDone) {
            return seen
        }
        val second = CompletableFuture<Result<Int>>()
        val thread = Thread { second.complete(runCatching { ask(key) { reads.incrementAndGet() } }) }
        thread.start()
        while (!second.isDone && thread.state == Thread.State.RUNNABLE) {
            Thread.onSpinWait()
        }
        key.release()
        val answers = listOf(first.join(), second.join().getOrThrow())
        seen += listOf(reads.get()) + answers
    }
}
