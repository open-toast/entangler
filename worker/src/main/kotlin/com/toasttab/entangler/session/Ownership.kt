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

import java.time.Duration
import java.time.Instant

internal class Ownership(
    private val claims: Claims
) {
    fun began(session: Session, concerned: List<Checkout>, actor: String?, at: Instant) {
        commands(session, concerned, actor, ended = null)
        concerned.forEach { session.shells.getOrPut(it.worktree.root, ::Shells).began(at) }
        if (actor == null) {
            concerned.forEach { session.own.getOrPut(it.worktree.root, ::Shells).began(at) }
        }
    }

    fun ended(session: Session, concerned: List<Checkout>, actor: String?, at: Instant, ended: Duration) {
        commands(session, concerned, actor, ended)
        concerned.forEach { session.shells[it.worktree.root]?.ended(at) }
        if (actor == null) {
            concerned.forEach { session.own[it.worktree.root]?.ended(at) }
        }
    }

    fun rested(session: Session, at: Instant) {
        (session.shells.values + session.own.values).forEach { it.rested(at) }
    }

    private fun commands(session: Session, concerned: List<Checkout>, actor: String?, ended: Duration?) {
        if (actor != null) {
            val unclaimed = session.checkouts.values.filter { it.commander == null || it.commander == actor }
            (concerned + unclaimed).distinct().forEach {
                it.commander = actor
                it.commandEnded = ended
            }
        }
    }

    fun commander(session: Session, checkout: Checkout): String? {
        val owner = checkout.commander?.takeIf { it in session.running }
        if (checkout.commandEnded?.let { checkout.lookStarted >= it } == true) {
            checkout.commander = null
        }
        return owner
    }

    fun assign(session: Session, state: FileState, commander: String?, written: Instant?) {
        state.left = null
        if (!state.edited || commander != null) {
            state.owner = commander ?: SOME_SUBAGENT.takeIf { session.running.isNotEmpty() && !own(session, written) }
        }
    }

    fun edits(state: FileState, actor: String?) {
        state.owner = actor
        state.left = null
    }

    fun working(session: Session, agent: String) {
        if (!session.running.add(agent)) {
            return
        }
        for (state in session.files.values.filter { it.left == agent && it.owner == null }) {
            state.owner = agent
            state.left = null
            forget(state)
        }
    }

    private fun forget(state: FileState) {
        state.delivered.clear()
        state.unplaced.clear()
        state.current?.folded?.clear()
        state.current?.untold?.clear()
    }

    private fun own(session: Session, written: Instant?): Boolean =
        written != null && session.own.values.any { it.covers(written) }

    fun release(session: Session, agent: String) {
        session.running -= agent
        session.told.forget(agent)
        session.awaiting -= agent
        session.awaited -= agent
        session.untoldUnchecked.keys.removeIf { it.first == agent }
        session.checkouts.values.filter { it.commander == agent }.forEach { it.commander = null }
        val unknown = SOME_SUBAGENT.takeIf { session.running.isEmpty() }
        for (state in session.files.values.filter { it.owner == agent || (unknown != null && it.owner == unknown) }) {
            state.left = agent.takeIf { state.owner == it }
            state.owner = null
            forget(state)
        }
    }

    fun mine(session: Session, actor: String?): List<FileState> =
        session.files.values.filter {
            it.edited && owns(session, actor, it) && !claims.heldByAnother(session, it.worktree.root.resolve(it.relPath))
        }

    fun others(session: Session, findings: (FileState) -> Boolean): Map<String, List<FileState>> =
        session.files.values
            .filter { it.edited && it.owner != null && findings(it) }
            .groupBy { answering(session, it) ?: SOME_SUBAGENT }

    fun answering(session: Session, state: FileState): String? =
        if (state.owner == SOME_SUBAGENT) session.running.singleOrNull() else state.owner

    fun owns(session: Session, actor: String?, state: FileState): Boolean =
        state.owner == actor || (state.owner == SOME_SUBAGENT && actor != null && session.running.singleOrNull() == actor)
}
