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

internal data class Listed(
    val pid: String,
    val parent: String,
    val elapsed: String,
    val cpu: String,
    val command: String,
)

internal fun processes(machine: Machine): List<Listed> =
    listed(machine.run(listOf("ps", "-eo", "pid,ppid,etime,pcpu,command"), null).output)

internal fun listed(listing: String): List<Listed> =
    listing
        .lines()
        .drop(1)
        .map { it.trim().split(Regex("\\s+"), COLUMNS) }
        .filter { it.size == COLUMNS }
        .map { (pid, parent, elapsed, cpu, command) -> Listed(pid, parent, elapsed, cpu, command) }

internal fun directoryOf(machine: Machine, pid: String): String =
    machine.run(listOf("lsof", "-a", "-p", pid, "-d", "cwd", "-Fn"), null).output

internal fun daemons(listing: List<Listed>, homes: List<String>): List<String> =
    listing.filter { process -> "GradleDaemon" in process.command && homes.any { it in process.command } }.map { it.pid }

internal fun isSession(command: String): Boolean =
    SESSION.containsMatchIn(command)

private const val COLUMNS = 5
private val SESSION = Regex("claude -p |codex exec --json")
