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

package com.toasttab.entangler.cli

import com.toasttab.entangler.Home
import com.toasttab.entangler.MEGABYTE
import com.toasttab.entangler.SHORT_COMMIT
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Updates
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.readText

internal class Status(
    private val home: Home,
    private val settings: Settings,
    private val updates: Updates,
    private val sessions: Sessions,
    private val fronts: Fronts,
    private val scheduler: Scheduler,
    private val cache: ResultCache,
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val toolchain: Toolchain,
    private val extensions: List<String>,
    private val watched: () -> Int,
) {
    fun render(): String {
        val runtime = Runtime.getRuntime()
        val pools = ManagementFactory.getMemoryPoolMXBeans().associate { it.name to it.usage.used / MEGABYTE }
        val up = Duration.ofMillis(ManagementFactory.getRuntimeMXBean().uptime).toSeconds()
        return buildString {
            append("pid ${ProcessHandle.current().pid()}, up $up s, port ${fronts.httpPort}, mode ${settings.mode()}, ")
            append("build ${updates.installed?.take(SHORT_COMMIT) ?: "unknown"}\n")
            updates.difference()?.let { append("$it\n") }
            append("logs ${home.logs}, cache ${home.cache}, runtime ${home.run}\n")
            append("java ${System.getProperty("java.vm.vendor")} ${Runtime.version()}, ${gc()}\n")
            append("sessions ${sessions.size}, MCP connections ${fronts.mcpConnections.get()}, analyzers ${scheduler.ids}, ")
            append("${scheduler.underWay()} jobs under way\n")
            append("${watched()} directories watched for changes\n")
            append(
                "sync through the Tooling API ${if (settings.incrementalSync) "on" else "off"}, its daemon's heap ${settings.syncDaemonHeap}\n"
            )
            wirings.routes().forEach { append("  sync of $it\n") }
            if (extensions.isNotEmpty()) {
                append("extensions ${extensions.joinToString(", ")}\n")
            }
            append(kept())
            append(
                "heap ${(runtime.totalMemory() - runtime.freeMemory()) / MEGABYTE} MB used of ${runtime.totalMemory() / MEGABYTE} MB committed, "
            )
            append("metaspace ${pools["Metaspace"]} MB, threads ${Thread.activeCount()}\n")
            for (repo in worktrees.repos()) {
                append("repository ${repo.main}, ${repo.checkouts().size} worktrees searched for build outputs\n")
                val buildJava = buildJava(repo.main)
                if (buildJava != null && buildJava != Runtime.version().feature()) {
                    append(
                        "  WARNING: this repository builds on Java $buildJava and the worker runs on ${Runtime.version().feature()}; JDK symbols can resolve differently than in the build\n"
                    )
                }
                val worktree = worktrees.at(repo.main) ?: continue
                wirings.describe(worktree).forEach { append("  build $it\n") }
                wirings
                    .failed()
                    .filter { it.root != repo.main && it.root in repo.checkouts() }
                    .forEach { append("  build ${it.build} of ${it.root}: last sync ${it.told}\n") }
                val wiring = wirings.of(worktree)
                wiring.tools().forEach { tool ->
                    val missing =
                        tool.jars.count { jar -> if (jar.startsWith('/')) !Path.of(jar).exists() else toolchain.built(worktree, jar) == null }
                    val state =
                        when {
                            tool.jars.isEmpty() -> "not resolved${tool.unable?.let { ": $it" }.orEmpty()}"
                            missing > 0 -> "$missing of ${tool.jars.size} jars are gone"
                            else -> "${tool.jars.size} jars"
                        }
                    append("  tool ${listOfNotNull(tool.name, tool.version).joinToString(" ")}: $state\n")
                }
                wiring.artifacts().forEach { artifact ->
                    val built = toolchain.built(worktree, artifact)?.let { "$it (${Files.getLastModifiedTime(it).toInstant()})" }
                    append("  built $artifact: ${built ?: "not built in any worktree"}\n")
                }
            }
        }
    }

    private fun kept(): String {
        val (holding, displaced) = scheduler.holding()
        val (rests, closed) = sessions.rested
        return "kept: ${scheduler.kept().joinToString(", ")}, held by $holding of at most ${settings.agentLimit} agent sessions, " +
            "${cache.inMemory()}\n" +
            "released: ${sessions.resting} sessions resting, $rests rests after ${settings.agentIdle.toMinutes()} idle minutes closed " +
            "$closed compiler sessions, $displaced sessions gave theirs up to the limit\n"
    }

    private fun gc(): String =
        ManagementFactory.getGarbageCollectorMXBeans().joinToString(", ") {
            "${it.name} ${it.collectionCount} collections ${it.collectionTime} ms"
        }

    private fun buildJava(root: Path): Int? =
        root
            .resolve("gradle/gradle-daemon-jvm.properties")
            .takeIf { it.exists() }
            ?.readText()
            ?.lineSequence()
            ?.firstNotNullOfOrNull { line -> line.substringAfter("toolchainVersion=", "").trim().toIntOrNull() }
}
