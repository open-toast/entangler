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

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.Deadlines
import com.toasttab.entangler.Quiet
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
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
    private val editors = ConcurrentHashMap<Path, Session>()
    private val holders = ConcurrentHashMap<Path, Session>()
    private val quiets = ConcurrentHashMap<String, Quiet>()
    private val sessions =
        Caffeine
            .newBuilder()
            .expireAfterAccess(kept)
            .ticker { now().toNanos() }
            .executor(Runnable::run)
            .removalListener<String, Session> { id, session, _ ->
                editors.values.removeIf { it === session }
                holders.values.removeIf { it === session }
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
        if (session.turn.isLocked) {
            quiets[session.id]?.touch()
        } else {
            rest()
        }
    }

    fun rest(): Int {
        val quiet = now() - idle
        var rested = 0
        for (session in sessions.asMap().values) {
            if (session.resting || session.heard > quiet || !session.turn.tryLock()) {
                continue
            }
            try {
                if (session.heard <= quiet) {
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

    fun edits(session: Session, file: Path) {
        editors[file] = session
        holders[file] = session
    }

    fun takes(session: Session, root: Path, file: Path, written: Instant?): Boolean {
        if (editedByAnother(session, file)) {
            return false
        }
        val ran = if (written == null) emptyList() else sessions.asMap().values.filter { it.shells[root]?.covers(written) == true }
        val others = ran.filter { it !== session }
        val holder =
            when {
                ran.isEmpty() || (others.isNotEmpty() && others.size < ran.size) -> holder(file) ?: session
                others.isEmpty() -> session
                else -> others.first()
            }
        holders[file] = holder
        return holder === session
    }

    fun heldByAnother(session: Session, file: Path): Boolean =
        editedByAnother(session, file) || holder(file)?.let { it !== session } == true

    private fun holder(file: Path): Session? {
        val holder = holders[file] ?: return null
        if (holder.lastEvent < clock.instant() - EDITOR_QUIET) {
            holders.remove(file, holder)
            return null
        }
        return holder
    }

    fun editedByAnother(session: Session, file: Path): Boolean {
        val editor = editors[file] ?: return false
        if (editor === session) {
            return false
        }
        if (editor.lastEvent < clock.instant() - EDITOR_QUIET) {
            editors.remove(file, editor)
            return false
        }
        return true
    }

    fun active(span: Duration): Int {
        val since = clock.instant() - span
        return sessions.asMap().values.count { it.lastEvent >= since }
    }
}

private val EDITOR_QUIET = Duration.ofMinutes(5)
