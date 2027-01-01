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

package com.toasttab.entangler.workspace

import com.github.benmanes.caffeine.cache.Scheduler
import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Kept
import com.toasttab.entangler.Spans
import com.toasttab.entangler.UNUSED
import com.toasttab.entangler.Watch
import com.toasttab.entangler.Watching
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.monotonic
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

internal class Repo(
    val main: Path,
    watching: Watching
) {
    private val bookkeeping = main.resolve(".git/worktrees")
    private val watch: Watch =
        watching.watch({ false }) { entry ->
            if (entry == null || entry == bookkeeping || entry.parent == bookkeeping || entry.name == LOCATION) {
                listed.changed(main)
            }
        }
    private val listed: Kept<Path, List<Path>> = Kept(UNUSED, ::monotonic, Scheduler.disabledScheduler(), { _, _ -> list() }) { watch.close() }

    fun checkouts(): List<Path> =
        listed.get(main)

    private fun list(): List<Path> {
        val entries = bookkeeping.takeIf { it.isDirectory() }?.listDirectoryEntries().orEmpty()
        if (!watch.cover(listOf(main.resolve(".git"), bookkeeping) + entries, emptyList())) {
            listed.changed(main)
        }
        return listOf(main) +
            entries.mapNotNull { entry ->
                entry
                    .resolve(LOCATION)
                    .takeIf { it.isRegularFile() }
                    ?.readText()
                    ?.trim()
                    ?.let { entry.resolve(it).normalize().parent }
                    ?.takeIf { it.isDirectory() }
            }
    }
}

internal class Worktree(
    spans: Spans,
    override val root: Path,
    val repo: Repo
) : Checkout {
    private val modules = Fresh<String, String>(spans, FRESH)

    fun buildRoots(): List<Path> =
        listOf(root) + repo.checkouts().filter { it != root }

    fun moduleOf(relPath: String): String? =
        modules
            .get(relPath.substringBeforeLast('/', "")) { start ->
                var directory = start
                while (directory.isNotEmpty() && BUILD_SCRIPTS.none { root.resolve("$directory/$it").exists() }) {
                    directory = directory.substringBeforeLast('/', "")
                }
                directory
            }
            .ifEmpty { null }
}

internal class Worktrees(
    private val spans: Spans,
    private val watching: Watching,
    private val userHome: Path,
) {
    private val repos = ConcurrentHashMap<Path, Repo>()
    private val byRoot = ConcurrentHashMap<Path, Worktree>()
    private val roots = Fresh<Path, Pair<Path, String>?>(spans, FRESH)

    fun repos(): List<Repo> =
        repos.values.sortedBy { it.main }

    fun find(file: Path): Pair<Worktree, String>? {
        val absolute = file.toAbsolutePath().normalize()
        if (absolute.isSymbolicLink()) {
            return null
        }
        val (root, within) = roots.get(absolute.parent ?: return null, ::checkout) ?: return null
        val relPath = if (within.isEmpty()) absolute.name else "$within/${absolute.name}"
        if ("/build/" in "/$relPath") {
            return null
        }
        return worktree(root) to relPath
    }

    fun at(directory: Path): Worktree? =
        roots.get(directory.toAbsolutePath().normalize(), ::checkout)?.let { worktree(it.first) }

    fun concerned(command: String, directory: Path?): List<Worktree> {
        val expanded = expand(command)
        val named = PATHS.findAll(expanded).mapNotNull { path -> runCatching { at(Path.of(path.value)) }.getOrNull() }.distinct().toList()
        if (directory == null) {
            return named
        }
        return (named + visits(expanded, directory).orEmpty().mapNotNull { runCatching { at(it) }.getOrNull() }).distinct()
    }

    fun ran(command: String, directory: Path): List<Worktree>? =
        visits(expand(command), directory)?.mapNotNull { runCatching { at(it) }.getOrNull() }?.distinct()

    fun ranIn(command: String, directory: Path): Worktree? =
        visits(expand(command), directory)?.map { runCatching { at(it) }.getOrNull() }?.distinct()?.singleOrNull()

    private fun visits(command: String, directory: Path): List<Path>? {
        val visited = mutableListOf<Path>()
        for (change in CHANGE.findAll(command)) {
            val into = change.groupValues[2].trim('"', '\'')
            if (change.groupValues[1] != "cd" || SHELL_ONLY.containsMatchIn(into)) {
                return null
            }
            visited.add((visited.lastOrNull() ?: directory).resolve(into).normalize())
        }
        return visited.ifEmpty { listOf(directory) }
    }

    private fun expand(command: String): String =
        command.replace("~/", "$userHome/").replace("\$HOME/", "$userHome/")

    private fun checkout(start: Path): Pair<Path, String>? {
        var directory: Path? = start
        while (directory != null && !directory.resolve(".git").exists()) {
            directory = directory.parent
        }
        val root = directory?.takeIf { it.resolve(WRAPPER).exists() } ?: return null
        val real = root.toRealPath()
        val inside = if (start.exists()) start.toRealPath() else real.resolve(root.relativize(start))
        return (real to real.relativize(inside).toString()).takeIf { inside.startsWith(real) }
    }

    private fun worktree(root: Path): Worktree =
        byRoot.computeIfAbsent(root) { _ ->
            val main = gitDirectory(root)?.toString()?.takeIf { LINKED in it }?.let { Path.of(it.substringBefore(LINKED)) }
            val shared = main?.let { runCatching { it.toRealPath() }.getOrDefault(it) } ?: root
            Worktree(spans, root, repos.computeIfAbsent(shared) { Repo(it, watching) })
        }
}

private const val LINKED = "/.git/worktrees/"
private const val LOCATION = "gitdir"

private val PATHS = Regex("""(?<![\w./~-])/[^\s'"`;&|()<>$*?\\]+""")

private val CHANGE = Regex("""(?:^|[;&|(\n])\s*(cd|pushd|popd)\b[ \t]*([^\s;&|()<>]*)""")

private val SHELL_ONLY = Regex("""^-?$|[`$*?\[{~]""")
