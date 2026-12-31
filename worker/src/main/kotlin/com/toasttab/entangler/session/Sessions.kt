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

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Deadlines
import com.toasttab.entangler.Quiet
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

internal class Sessions(
    kept: Duration,
    private val idle: Duration,
    private val now: () -> Duration,
    private val clock: InstantSource,
    private val deadlines: Deadlines,
    private val release: (String) -> Int
) {
    val claims: Claims = Claims(clock) { sessions.asMap().values }
    private val quiets = ConcurrentHashMap<String, Quiet>()
    private val sessions: Cache<String, Session> =
        Caffeine
            .newBuilder()
            .expireAfterAccess(kept)
            .ticker { now().toNanos() }
            .executor(Runnable::run)
            .removalListener<String, Session> { id, session, _ ->
                session?.let(claims::forget)
                quiets.remove(id)?.cancel()
            }
            .build<String, Session>()
    private val rests = AtomicInteger()
    private val closed = AtomicInteger()

    val size: Int
        get() {
            sessions.cleanUp()
            return sessions.estimatedSize().toInt()
        }

    val resting: Int
        get() = sessions.asMap().values.count { it.resting }

    val rested: Pair<Int, Int>
        get() = rests.get() to closed.get()

    fun known(id: String): Session? =
        sessions.getIfPresent(id)

    fun get(id: String): Session =
        sessions.get(id) { Session(id) }.also { session ->
            session.lastEvent = clock.instant()
            session.heard = now()
            quiets.computeIfAbsent(id) { Quiet(deadlines, idle, now) { idled(session) } }.touch()
        }

    private fun idled(session: Session) {
        if (session.turn.isLocked || session.handling.get() > 0) {
            quiets[session.id]?.touch()
        } else {
            rest()
        }
    }

    fun rest(): Int {
        val quiet = now() - idle
        var rested = 0
        for (session in sessions.asMap().values) {
            if (session.resting || session.heard > quiet || session.handling.get() > 0 || !session.turn.tryLock()) {
                continue
            }
            try {
                if (session.heard <= quiet && session.handling.get() == 0) {
                    session.rest()
                    closed.addAndGet(release(session.id))
                    rested++
                }
            } finally {
                session.turn.unlock()
            }
        }
        rests.addAndGet(rested)
        return rested
    }

    fun active(span: Duration): Int {
        val since = clock.instant() - span
        return sessions.asMap().values.count { it.lastEvent >= since }
    }
}
