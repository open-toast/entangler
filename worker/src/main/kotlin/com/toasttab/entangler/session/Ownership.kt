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
    fun began(session: Session, concerned: List<Checkout>, claimed: List<Checkout>, actor: String?, at: Instant) {
        commands(claimed, actor, ended = null)
        concerned.forEach { session.shells.getOrPut(it.worktree.root, ::Shells).began(at) }
        claimed.forEach { session.commands.getOrPut(actor.orEmpty() to it.worktree.root, ::Shells).began(at) }
    }

    fun ended(session: Session, concerned: List<Checkout>, claimed: List<Checkout>, actor: String?, at: Instant, ended: Duration) {
        commands(claimed, actor, ended)
        concerned.forEach { session.shells[it.worktree.root]?.ended(at) }
        claimed.forEach { session.commands[actor.orEmpty() to it.worktree.root]?.ended(at) }
    }

    fun rested(session: Session, at: Instant) {
        (session.shells.values + session.commands.filterKeys { it.first.isEmpty() }.values).forEach { it.rested(at) }
    }

    private fun commands(claimed: List<Checkout>, actor: String?, ended: Duration?) {
        if (actor != null) {
            claimed.forEach {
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
        val root = state.worktree.root
        val during = { actor: String? -> written != null && session.commands[actor.orEmpty() to root]?.covers(written) == true }
        val wrote = session.running.filter(during)
        val unseen = commander?.takeIf { written == null && session.scopes.holds(it, root) }
        val claimed = unseen ?: commander?.takeIf { it in wrote } ?: wrote.singleOrNull()
        state.left = null
        if (!state.edited || claimed != null) {
            val theirs = !during(null) && (wrote.isNotEmpty() || session.running.any { session.scopes.holds(it, root) })
            state.owner = claimed ?: SOME_SUBAGENT.takeIf { theirs }
        }
        val owner = state.owner
        if (owner != SOME_SUBAGENT && during(owner)) {
            session.scopes.add(owner, root)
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
            it.edited &&
                session.scopes.holds(actor, it.worktree.root) &&
                owns(session, actor, it) &&
                !claims.heldByAnother(session, it.worktree.root.resolve(it.relPath))
        }

    fun others(session: Session, findings: (FileState) -> Boolean): Map<String, List<FileState>> =
        session.files.values
            .filter { it.edited && it.owner != null && findings(it) }
            .groupBy { answering(session, it) ?: SOME_SUBAGENT }

    fun answering(session: Session, state: FileState): String? =
        if (state.owner == SOME_SUBAGENT) {
            session.running.singleOrNull { session.scopes.holds(it, state.worktree.root) }
        } else {
            state.owner
        }

    fun owns(session: Session, actor: String?, state: FileState): Boolean =
        state.owner == actor || (state.owner == SOME_SUBAGENT && actor != null && answering(session, state) == actor)
}
