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

import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap

internal class Claims(
    private val clock: InstantSource,
    private val sessions: () -> Collection<Session>
) {
    private val editors = ConcurrentHashMap<Path, Session>()
    private val holders = ConcurrentHashMap<Path, Session>()

    @Synchronized
    fun forget(session: Session) {
        editors.values.removeIf { it === session }
        holders.values.removeIf { it === session }
    }

    @Synchronized
    fun edits(session: Session, file: Path) {
        editors[file] = session
        holders[file] = session
    }

    @Synchronized
    fun takes(session: Session, root: Path, file: Path, written: Instant?): Claim {
        if (editedByAnother(session, file)) {
            return Claim.OTHERS
        }
        if (editors[file] === session) {
            holders[file] = session
            return Claim.MINE
        }
        val ran = if (written == null) emptyList() else sessions().filter { it.shells[root]?.covers(written) == true }
        val held = holder(file)
        val near =
            when {
                ran.isNotEmpty() -> ran
                held != null -> listOf(held)
                else -> sessions().filter { it.scopes.within(root) && (it === session || works(it, root)) }
            }
        if (near.isEmpty()) {
            return Claim.OTHERS
        }
        if (near.size == 1) {
            holders[file] = near.single()
            return if (near.single() === session) Claim.MINE else Claim.OTHERS
        }
        holders.remove(file)
        return if (session in near) Claim.SHARED else Claim.OTHERS
    }

    private fun works(session: Session, root: Path): Boolean =
        session.shells[root] != null && session.lastEvent >= clock.instant() - EDITOR_QUIET

    @Synchronized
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

    @Synchronized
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
}

internal enum class Claim {
    MINE,

    OTHERS,

    SHARED,
}

private val EDITOR_QUIET = Duration.ofMinutes(5)
