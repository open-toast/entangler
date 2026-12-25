package com.toasttab.entangler.cli

import com.toasttab.entangler.Home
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
import java.time.Instant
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
) {
    private val started = Instant.now()

    fun render(): String {
        val runtime = Runtime.getRuntime()
        val pools = ManagementFactory.getMemoryPoolMXBeans().associate { it.name to it.usage.used / MEGABYTE }
        val up = Duration.between(started, Instant.now()).toSeconds()
        return buildString {
            val port = fronts.httpPort ?: "${home.httpPort()} could not be listened on"
            append("pid ${ProcessHandle.current().pid()}, up $up s, port $port, mode ${settings.mode()}, ")
            append("build ${updates.installed?.take(SHORT_COMMIT) ?: "unknown"}\n")
            updates.difference()?.let { append("$it\n") }
            append("java ${System.getProperty("java.vm.vendor")} ${Runtime.version()}, ${gc()}\n")
            append("sessions ${sessions.size}, codex connections ${fronts.mcpConnections.get()}, analyzers ${scheduler.ids}, ")
            append("${scheduler.underWay()} jobs under way\n")
            append("kept: ${scheduler.kept().joinToString(", ")}, ${cache.inMemory()}\n")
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
                val wiring = wirings.of(worktree)
                wiring.tools().forEach { (tool, version) ->
                    append("  tool ${tool.key} $version: ${if (toolchain.tool(tool, version) != null) "ready" else "missing"}\n")
                }
                wiring.artifacts().forEach { artifact ->
                    val built = toolchain.built(worktree, artifact)?.let { "$it (${Files.getLastModifiedTime(it).toInstant()})" }
                    append("  built $artifact: ${built ?: "not built in any worktree"}\n")
                }
            }
        }
    }

    private fun gc(): String =
        ManagementFactory.getGarbageCollectorMXBeans().joinToString(", ") {
            "${it.name} ${it.collectionCount} collections ${it.collectionTime} ms"
        }

    private fun buildJava(root: Path): Int? =
        root.resolve("gradle/gradle-daemon-jvm.properties").takeIf { it.exists() }?.let { file ->
            file.readText().lineSequence().firstNotNullOfOrNull { line -> line.substringAfter("toolchainVersion=", "").trim().toIntOrNull() }
        }
}

private const val MEGABYTE = 1024 * 1024
private const val SHORT_COMMIT = 7
