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

package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.Context

internal class Stop(
    machine: Machine
) : ProjectCommand(machine, "stop") {

    override fun help(context: Context): String =
        """
        Ends a running matrix: its runners, its agent sessions and its Gradle daemons.

        The runners are the steps command and the run commands it started. The agent sessions are those at work in a stream's
        checkout, each with everything it started. The Gradle daemons are those of the streams' Gradle user homes.

        Ending the steps command alone leaves its sessions running: an agent session outlives the runner that started it, keeps
        editing the checkout and keeps spending. Run this before starting the matrix again, and check with the watch command
        that no session is left.
        """.trimIndent()

    override fun run() {
        val project = project()
        val worktrees = project.streams.values.map { project.worktree(it).toString() }
        val homes = project.gradleHomes().map { it.toString() }
        val ended = ending(processes(machine), machine.own, worktrees, homes) { directoryOf(machine, it) }
        ended.forEach { machine.run(listOf("kill", "-9", it), null) }
        echo("ended ${ended.size} processes")
    }
}

internal fun ending(
    listing: List<Listed>,
    own: String,
    worktrees: List<String>,
    homes: List<String>,
    directoryOf: (String) -> String
): List<String> {
    val children = listing.groupBy({ it.parent }, { it.pid })
    val parents = listing.associate { it.pid to it.parent }
    val mine = generateSequence(own) { parents[it] }.takeWhile { it in parents }.toSet()

    fun tree(pid: String): List<String> =
        listOf(pid) + children[pid].orEmpty().flatMap { tree(it) }
    return listing
        .flatMap { process ->
            when {
                RUNNER.containsMatchIn(process.command) -> tree(process.pid)
                isSession(process.command) -> if (worktrees.any { it in directoryOf(process.pid) }) tree(process.pid) else emptyList()
                else -> emptyList()
            }
        }
        .plus(daemons(listing, homes))
        .distinct()
        .filterNot { it in mine }
}

private val RUNNER = Regex(Regex.escape(MAIN) + " project (steps|run)\\b")
