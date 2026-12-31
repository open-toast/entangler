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

package com.toasttab.entangler.analyzer.api

import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function

const val ENTERED = "entangler.session.entered"

class Entered(
    private val requests: () -> List<Thread>
) : Function<Any, Runnable> {
    private val inside = ConcurrentHashMap<Thread, Any>()
    private val seen = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()))
    private val together = AtomicInteger()

    val most: Int
        get() = together.get()

    val sessions: Int
        get() = seen.size

    override fun apply(session: Any): Runnable {
        val thread = Thread.currentThread()
        seen += session
        inside[thread] = session
        count(session)
        while (requests().any { it !== thread && !settled(it) }) {
            Thread.onSpinWait()
            count(session)
        }
        count(session)
        return Runnable { inside.remove(thread) }
    }

    private fun count(session: Any) {
        together.accumulateAndGet(inside.values.count { it === session }, ::maxOf)
    }

    private fun settled(request: Thread): Boolean =
        inside.containsKey(request) || (request.state != Thread.State.NEW && request.state != Thread.State.RUNNABLE)

    fun <T> install(block: () -> T): T {
        System.getProperties()[ENTERED] = this
        try {
            return block()
        } finally {
            System.getProperties().remove(ENTERED)
        }
    }
}
