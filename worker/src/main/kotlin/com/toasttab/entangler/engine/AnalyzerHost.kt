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

package com.toasttab.entangler.engine

import com.toasttab.entangler.Disk
import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Home
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Spans
import com.toasttab.entangler.analyzer.api.Baselines
import com.toasttab.entangler.analyzer.api.Build
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.FileFacts
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Jars
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.KeptTree
import com.toasttab.entangler.analyzer.api.Limits
import com.toasttab.entangler.analyzer.api.Memo
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.Processes
import com.toasttab.entangler.analyzer.api.Scratch
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.ToolHalves
import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.WholeJars
import com.toasttab.entangler.analyzer.api.gitReads
import com.toasttab.entangler.workspace.GIT_COMMAND
import com.toasttab.entangler.workspace.GIT_STARTED
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.WRAPPER
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.building
import com.toasttab.entangler.workspace.execute
import com.toasttab.entangler.workspace.git
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries

internal class AnalyzerHost(
    private val spans: Spans,
    private val home: Home,
    settings: Settings,
    private val toolchain: Toolchain,
    private val wirings: Wirings,
    private val models: ModuleModels,
    override val baselines: Baselines,
    private val shadows: Shadows,
    private val disk: Disk,
) : Host,
    Build,
    ToolHalves,
    Scratch,
    Processes {
    private val differing = Fresh<Path, List<String>>(spans, FRESH)
    private val written = Fresh<Path, Long>(spans, FRESH)
    private val reported = Fresh<Pair<Worktree, List<String>>, Jars>(spans, FRESH)
    private val walked = Fresh<Path, Walk>(spans, Duration.ZERO)
    private val reread = Fresh<List<Any?>, Unit>(spans, Duration.ZERO)
    private val asked = Fresh<Pair<Path, String?>, Unit>(spans, Duration.ZERO)
    private val whole = WholeJars(disk, home.scratch.resolve("jars"))
    private val pools = CopyOnWriteArrayList<Loaders<*>>()
    private val walkers =
        ThreadPoolExecutor(
            WALKS_AT_ONCE,
            WALKS_AT_ONCE,
            WALKER_IDLE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
            Thread.ofPlatform().daemon().name("walk-", 0).factory(),
        )
            .also { it.allowCoreThreadTimeOut(true) }

    override val files: FileFacts = disk
    override val build: Build = this
    override val tools: ToolHalves = this
    override val scratch: Scratch = this
    override val processes: Processes = this
    override val limits =
        object : Limits {
            override val sessions = settings.sessionLimit
        }

    override val directory: Path = home.tools
    override val cache: Path = home.cache
    override val temporary: Path = home.scratch
    override val empty: Path by lazy { home.scratch.resolve("empty").createDirectories() }

    override fun <K : Any, V> fresh(): Memo<K, V> =
        Fresh(spans, FRESH)

    override fun <K : Any, V> spanned(what: String): Memo<K, V> {
        val kept = Fresh<K, V>(spans, Duration.ZERO)
        return object : Memo<K, V> {
            override fun get(key: K, read: (K) -> V): V =
                kept.get(key) {
                    spans.current()?.count(what)
                    read(it)
                }
        }
    }

    override fun <S : Any> pool(settings: Class<S>): ToolPool<S> =
        Loaders(settings).also { pools += it }

    fun shed(): Int =
        pools.sumOf { it.shed() }

    fun spare(): Spared =
        pools.map { it.spare() }.fold(Spared(0, 0), Spared::plus)

    override fun wiring(checkout: Checkout): Synced =
        wirings.of(worktree(checkout))

    override fun outdated(target: Target): Boolean {
        val worktree = worktree(target.checkout)
        val outdated = wirings.outdated(worktree, target.relPath).isNotEmpty()
        if (outdated && !target.read) {
            asked.get(worktree.root to worktree.moduleOf(target.relPath)) {
                spans.current()?.count(SYNC_ASKED)
                wirings.ask(worktree, target.relPath)
            }
        }
        return outdated
    }

    override fun there(checkout: Checkout, relPath: String, moment: Instant): Boolean? =
        wirings.there(worktree(checkout), relPath, moment)

    override fun relist(target: Target) {
        if (!target.read) {
            wirings.ask(worktree(target.checkout), target.relPath)
        }
    }

    override fun failedSync(checkout: Checkout, relPath: String): String? =
        wirings.failed(worktree(checkout), relPath)?.told

    override fun standingSync(checkout: Checkout, relPath: String): String? =
        wirings.standing(worktree(checkout), relPath)

    override fun rescripted(checkout: Checkout, relPath: String, origin: Path): Boolean =
        wirings.rescripted(worktree(checkout), relPath, origin)

    override fun resyncs(checkout: Checkout, relPath: String, changed: String): Boolean {
        val worktree = worktree(checkout)
        val file = worktree.root.resolve(changed).normalize()
        val sets = worktree.root.resolve(worktree.moduleOf(relPath).orEmpty()).resolve(SOURCES_DIRECTORY)
        val own = listOf(home.root, home.cache, home.run, home.tools)
        return gitReads(changed) ||
            changed.substringAfterLast('/') == WRAPPER ||
            file.startsWith(sets) ||
            own.any(file::startsWith) ||
            wirings.of(worktree).resyncs(relPath, changed)
    }

    override fun classpath(checkout: Checkout, module: String, sources: String): ModuleClasspath? =
        models.find(worktree(checkout), module, sources)

    override fun classpath(checkout: Checkout, module: String, sources: String, variant: String): ModuleClasspath? =
        models.of(worktree(checkout), module, sources, variant)

    override fun compiled(checkout: Checkout, module: String, task: String): ModuleClasspath? =
        models.compiled(worktree(checkout), module, task)

    override fun reread(checkout: Checkout, module: String, sources: String, task: String?) =
        reread.get(listOf(checkout.root, module, sources, task)) {
            spans.current()?.count(REREAD)
            models.reread(worktree(checkout), module, sources, task)
        }

    override fun asked(checkout: Checkout, module: String, sources: String): List<ModuleClasspath> =
        models.asked(worktree(checkout), module, sources)

    override fun building(checkout: Checkout): Boolean =
        building(checkout.root) { ProcessHandle.of(it).isPresent } && !wirings.running(worktree(checkout))

    override fun built(checkout: Checkout, relPath: String): Path? =
        toolchain.built(worktree(checkout), relPath)

    override fun whole(jar: Path): Path? =
        whole.of(jar)

    override fun jars(checkout: Checkout, paths: List<String>): Jars =
        reported.get(worktree(checkout) to paths) { (worktree, _) ->
            val found = paths.map { if (it.startsWith('/')) Path.of(it) else toolchain.built(worktree, it) ?: worktree.root.resolve(it) }
            val missing = paths.zip(found).firstOrNull { (_, file) -> !disk.exists(file) }?.first
            val copies = paths.zip(found).map { (path, file) -> if (path.startsWith('/') || !disk.exists(file)) file else whole.of(file) }
            val files = copies.zip(found).map { (copy, file) -> copy ?: file }
            Jars(files, disk.stamp(files), missing, paths.zip(copies).firstOrNull { (_, copy) -> copy == null }?.first)
        }

    override fun differing(checkout: Checkout): List<String> =
        differing.get(checkout.root) { readTreeState(it, ::counted)?.present.orEmpty() }

    override fun written(path: Path): List<Pair<Path, Long>> =
        walk(path).files

    private fun walk(path: Path): Walk =
        walked.get(path) { under ->
            spans.current()?.count(WALKED)
            val found = mutableListOf<Pair<Path, Long>>()
            var generating = 0L
            val keep = { file: Path, facts: BasicFileAttributes ->
                if (facts.isRegularFile) {
                    found += file to facts.lastModifiedTime().toMillis()
                }
                if (!file.toString().endsWith(KOTLIN)) {
                    val written = if (facts.isSymbolicLink) file.toFile().lastModified() else facts.lastModifiedTime().toMillis()
                    generating = maxOf(generating, written)
                }
                false
            }
            if (Files.exists(under)) {
                Files.find(under, Int.MAX_VALUE, keep).use { it.count() }
            }
            Walk(found, generating)
        }

    override fun written(paths: List<Path>): List<List<Pair<Path, Long>>> {
        val span = spans.current()
        val reads =
            paths.distinct().associateWith { path ->
                CompletableFuture.supplyAsync({ if (span == null) written(path) else span.during { written(path) } }, walkers)
            }
        try {
            return paths.map { reads.getValue(it).join() }
        } catch (failure: CompletionException) {
            throw failure.cause ?: failure
        }
    }

    override fun generatedFrom(directory: Path): Long =
        written.get(directory) { module ->
            val scripts = runCatching { module.listDirectoryEntries("*.gradle*") }.getOrDefault(emptyList())
            maxOf(scripts.maxOfOrNull { it.toFile().lastModified() } ?: 0, walk(module.resolve(SOURCES_DIRECTORY)).generating)
        }

    override fun <T> copy(relPath: String, content: String, block: (Path) -> T): T =
        shadows.copy(relPath, content, block)

    override fun <T> kept(key: String, relPath: String, content: String, block: (KeptTree) -> T): T =
        shadows.kept(key, relPath, content, block)

    override fun release(key: String) {
        shadows.release(key)
    }

    override fun trim() {
        shadows.trim()
    }

    override fun run(command: List<String>, directory: Path, input: ByteArray, limit: Duration): Printed {
        if (command.firstOrNull() == GIT_COMMAND) {
            spans.current()?.count(GIT_STARTED)
        }
        return execute(command, directory, emptyMap(), input, limit, errors = true)
    }

    private fun counted(root: Path, arguments: List<String>): String? {
        spans.current()?.count(GIT_STARTED)
        return git(root, arguments)
    }

    private fun worktree(checkout: Checkout): Worktree =
        checkout as Worktree
}

private class Walk(
    val files: List<Pair<Path, Long>>,
    val generating: Long
)

private const val SOURCES_DIRECTORY = "src"
private const val WALKS_AT_ONCE = 8
private const val WALKER_IDLE_SECONDS = 10L

internal const val WALKED = "walked"

internal const val REREAD = "reread"

internal const val SYNC_ASKED = "asked"
