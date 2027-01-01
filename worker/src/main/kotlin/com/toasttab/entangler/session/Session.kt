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

package com.toasttab.entangler.session

import com.toasttab.entangler.analyzer.api.Unchecked
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock

internal class Carried(
    val undone: List<FileState>,
    val unanalyzed: List<FileState>,
    val unread: List<Path>,
    val unplaced: List<FileState>,
)

internal class Session(
    val id: String
) {
    /**
     * Hold this lock while reading or changing session state, but release it before waiting so other agents in the session
     * can handle events.
     */
    val turn = ReentrantLock()

    /** Hold [turn] exactly once before calling. A single unlock would leave a reentrant caller holding the lock during [block]. */
    inline fun <T> away(block: () -> T): T {
        turn.unlock()
        try {
            return block()
        } finally {
            turn.lock()
        }
    }

    val planning = Semaphore(PLANS_AT_ONCE)

    val handling = AtomicInteger()

    @Volatile
    var heard: Duration = Duration.ZERO

    var resting = false

    val files = mutableMapOf<Path, FileState>()

    @Volatile
    var lastEvent: Instant = Instant.EPOCH

    val told = Ledger()

    val checkouts = mutableMapOf<Path, Checkout>()

    val shells = ConcurrentHashMap<Path, Shells>()

    val commands = ConcurrentHashMap<Pair<String, Path>, Shells>()

    val scopes = Scopes()

    val running = mutableSetOf<String>()

    var left: List<Told> = emptyList()

    var awaiting: Set<String?> = emptySet()

    val untoldUnchecked = linkedMapOf<Pair<String?, String>, Triple<String, Unchecked, String?>>()

    var carried: Carried? = null

    val warming = mutableSetOf<Any>()

    val awaited = mutableMapOf<String?, Set<Any>>()

    fun rest() {
        resting = true
        files.values.removeIf { !it.edited }
        for (state in files.values) {
            state.before = state.baseline?.content
            state.baseline = null
            state.baselineKnown = false
            state.current = null
            state.unmark()
        }
        for (checkout in checkouts.values) {
            checkout.survey = null
            checkout.looked = false
        }
    }
}

internal class Scopes {
    private val roots = ConcurrentHashMap<String, MutableSet<Path>>()

    fun add(actor: String?, root: Path) {
        roots.computeIfAbsent(actor.orEmpty()) { ConcurrentHashMap.newKeySet() }.add(root)
    }

    fun holds(actor: String?, root: Path): Boolean =
        roots[actor.orEmpty()]?.contains(root) == true

    fun within(root: Path): Boolean =
        roots.values.any { root in it }
}

internal const val PLANS_AT_ONCE = 4
