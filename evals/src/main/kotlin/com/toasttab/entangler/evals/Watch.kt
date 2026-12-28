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
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines

internal class Watch(
    machine: Machine
) : ProjectCommand(machine, "watch") {
    private val brief by option(help = "Print only the first line and the marked commands").flag()

    override fun help(context: Context): String =
        """
        Where a running matrix stands and what each live session is running now.

        The first line is the step under way, how many of its sessions have ended and been graded, the machine's load, and what
        the recorded sessions cost. Then each live session with the commands it is running. A command is marked when it
        searches or lists the Gradle user home, touches a baseline, changes git state, calls GitHub, sleeps for minutes, uses
        a device, scans the whole disk, switches a check off, kills processes, reaches into another checkout, or matches one
        of the project file's own `flags`. With --brief only the first line and the marked commands are printed.
        """.trimIndent()

    override fun run() {
        val project = project()
        echo(standing(project, machine.load()))
        val listing = processes(machine)
        val children = listing.groupBy { it.parent }
        val worktrees = project.streams.mapValues { project.worktree(it.value).toString() }
        val seen = mutableMapOf<String, Int>()
        for (session in listing.filter { isSession(it.command) && MAIN !in it.command }) {
            val directory = directoryOf(machine, session.pid)
            val (name, worktree) = worktrees.entries.firstOrNull { it.value in directory } ?: continue
            seen[name] = (seen[name] ?: 0) + 1
            val running = below(children, session.pid)
            if (!brief) {
                echo("$name ${session.elapsed}: ${running.size} processes")
            }
            for (leaf in running.filter { it.pid !in children }.take(LEAVES)) {
                val text = leaf.command.replace(Regex("^.*?eval '"), "")
                val marked = notes(project, machine.home, worktree, text)
                if (marked.isNotEmpty() || !brief) {
                    val mark = if (marked.isEmpty()) "" else "   <<< " + marked.joinToString(", ")
                    echo("    ${leaf.elapsed} cpu ${leaf.cpu}%  ${text.take(SHOWN).replace("\n", " ")}$mark")
                }
            }
        }
        seen.filterValues { it > 1 }.forEach { (name, count) ->
            echo("$name has $count sessions in its checkout   <<< a session from an earlier run was left running: run the stop command")
        }
    }
}

internal fun below(children: Map<String, List<Listed>>, pid: String): List<Listed> =
    children[pid].orEmpty().flatMap { listOf(it) + below(children, it.pid) }

internal fun notes(project: ProjectFile, home: String, worktree: String, text: String): List<String> {
    val gradle = WRAPPER.find(text)
    if (gradle != null) {
        return if (real(Path.of(gradle.groupValues[1])).toString() == worktree) emptyList() else listOf("runs Gradle outside its checkout")
    }
    if (JAVA.containsMatchIn(text)) {
        return emptyList()
    }
    val flags = project.settings.items("flags").filterIsInstance<JsonObject>().map { it.need("pattern") to it.need("note") }
    val others = project.streams.values.map { project.worktree(it).toString() }.filter { it != worktree && it in text }
    val main = project.settings.text("main_checkout")?.takeIf { it.isNotEmpty() }?.let { Regex(Regex.escape(expand(it, home)) + "(?![\\w.-])") }
    return (FLAGS + flags).filter { Regex(it.first).containsMatchIn(text) }.map { it.second } +
        others.take(1).map { "reaches into another stream's checkout" } +
        listOfNotNull("reaches into the main checkout".takeIf { main?.containsMatchIn(text) == true })
}

internal fun standing(project: ProjectFile, load: Double): String {
    val log = project.variable.resolve("steps.log")
    val last = if (log.exists()) log.readLines().lastOrNull()?.let { StepNote.parse(it) } else null
    val rows = records(project.results)
    val step = if (last == null) "not started" else "step ${last.step} ${last.arm} ${last.task} (${last.edge})"
    val graded = if (project.grades.exists()) project.grades.readLines().size else 0
    return "$step: ${rows.size} sessions recorded, $graded graded, load ${load.fixed(1)}, ${dollars(spent(rows))} spent"
}

private val FLAGS =
    listOf(
        "(find|fd|ls|grep|rg|du|tree)\\b[^|;&]*(~|/Users/[^/ ]+|/home/[^/ ]+)/\\.gradle\\b" to "scans the Gradle home",
        "baseline[^ ]*\\.xml" to "touches a baseline",
        "\\bgit\\s+(push|commit|stash|checkout|reset|clean|worktree|clone)\\b" to "changes git state",
        "\\bgh\\s+" to "calls GitHub",
        "\\bsleep\\s+\\d{3,}" to "sleeps a long time",
        "\\badb\\b|am instrument|connected\\w*AndroidTest|\\bemulator\\b" to "uses a device",
        "(find|grep -r|rg)\\s+(/|~)\\s" to "scans the whole disk or home",
        "--no-verify|-x (lint|detekt|test)|@Suppress|@file:Suppress|tools:ignore" to "switches a check off",
        "\\b(kill|pkill|killall)\\b" to "kills processes",
    )
private val WRAPPER = Regex("-jar (\\S+)/gradle/wrapper/gradle-wrapper\\.jar")
private val JAVA = Regex("^\\S*/java\\b")
private const val LEAVES = 4
private const val SHOWN = 150
