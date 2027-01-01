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

package com.toasttab.entangler.analyzer.api

import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/** Worker services available to an analyzer. */
interface Host {
    /** Information about files the worker doesn't own. */
    val files: FileFacts

    /** Build operations for a checkout. */
    val build: Build

    /** The execution environment for analyzers' tool halves. */
    val tools: ToolHalves

    /** Directories and file trees for analyzer output. */
    val scratch: Scratch

    /** Per-file baselines extracted from repository-wide baselines. */
    val baselines: Baselines

    /** A runner for external commands with a timeout per command. */
    val processes: Processes

    /** Limits set at worker startup. */
    val limits: Limits

    /** Creates a separate short-lived cache for values other programs can change. The next lookup after a value expires reads it again. */
    fun <K : Any, V> fresh(): Memo<K, V>

    /**
     * Creates a separate cache that reads each key once per span of work, such as the end of a turn. The span counts each
     * read under [what]. Outside a span, every request reads the key again. The cache has no time-based retention.
     */
    fun <K : Any, V> spanned(what: String): Memo<K, V>
}

/** A cache keyed by request. Concurrent lookups for the same key wait for the first read to finish. */
interface Memo<K : Any, V> {
    /** Returns the cached value for [key], or calls [read] to get it on a cache miss. */
    fun get(key: K, read: (K) -> V): V
}

/** Cached facts about files the worker doesn't own. Each fact is read at most once while the file stays unchanged. */
interface FileFacts {
    /** Returns a stamp based on each file's path, modification time and size. For directories, it also includes the entry names. */
    fun stamp(files: List<Path?>): String

    /** Returns a stamp based on the path, modification time and size of [file]. For directories, it also includes the entry names. */
    fun stamp(file: Path?): String

    /** Returns true if [file] exists. */
    fun exists(file: Path): Boolean

    /** Returns a content identifier that's the same for identical files across checkouts. */
    fun identity(files: List<Path?>): String

    /** Returns the text of [file], or null if it can't be read. */
    fun text(file: Path): String?

    /** Returns the contents of [file], or null if it isn't a regular file or exceeds the analyzer's size limit. */
    fun source(file: Path): String?

    /**
     * Returns a content identifier for the bytes [source] returns for [file], or null if [source] returns null. Reads the
     * file unless the file system confirms it hasn't changed since the last read.
     */
    fun sourceName(file: Path): String?

    /**
     * Returns the result of applying [told] to the text of [file], or an empty set if the file can't be read. Always pass the
     * same [told] for a given file.
     */
    fun names(file: Path, told: (String) -> Set<String>): Set<String>

    /**
     * Returns the dotted names of packages containing classes in the jar or directory at [classes]. Returns an empty set if it
     * can't be read.
     */
    fun packages(classes: Path): Set<String>

    /** Returns a sorted list of jars directly inside [directory]. */
    fun jars(directory: Path): List<Path>
}

/**
 * The current state of the jars the sync reported for an analyzer.
 *
 * @property files paths to the jars
 * @property stamp an identifier for the current state of the files
 * @property missing the first missing jar's path as reported by the sync, or null if all jars are present
 * @property partial the path reported by the sync for the first incomplete jar built by the repository, or null if all
 *     such jars are complete
 */
class Jars(
    val files: List<Path>,
    val stamp: String,
    val missing: String?,
    val partial: String?,
)

/** Returns the skip message for an incomplete [jar] built by the repository. */
fun partial(jar: String): String =
    "$jar is not a whole jar, as while its build writes it: check the file again once it is built"

/** Build information from the checkout's sync and build outputs. */
interface Build {
    /** Returns a snapshot of the checkout's build configuration from the last sync. Call once per plan to keep all reads consistent. */
    fun wiring(checkout: Checkout): Synced

    /**
     * Returns true if any build needed to analyze [target] has a stale sync for this checkout. If so, requests a sync for
     * edited files and files explicitly submitted for analysis. Files that were only [read][Target.read] don't trigger a
     * sync.
     */
    fun outdated(target: Target): Boolean

    /**
     * Returns a sentence fragment to follow the name of the sync for the build containing [relPath]. It gives the time of
     * the last failure, the first line of Gradle's error and the retry time. Returns null if the last sync didn't fail, its
     * inputs have changed or another sync is running or queued.
     */
    fun failedSync(checkout: Checkout, relPath: String): String?

    /**
     * Returns the reason [relPath] still needs a sync and explains why no new sync is requested. The last sync read the
     * current checkout and left the problem unresolved. Returns null if the file needs no sync or a sync has been or will
     * be requested for it.
     */
    fun standingSync(checkout: Checkout, relPath: String): String?

    /**
     * Returns true if the file at [relPath] is known to have existed when the sync began at [moment]. To allow for
     * filesystem timestamp precision, the creation time must be at least two seconds earlier unless the worker already saw
     * the same file before the sync. Returns null if the file is missing.
     */
    fun there(checkout: Checkout, relPath: String, moment: Instant): Boolean?

    /**
     * Requests a sync to refresh the input list of a task that [may read][Tooling.listing] the target file. The file must
     * exist now and its presence at the last listing must be uncertain. Skips the request if the file was only
     * [read][Target.read].
     */
    fun relist(target: Target)

    /**
     * Returns true if the build script for the project containing [relPath] has changed since sync and the lint model at
     * [origin] either predates the script or comes from a checkout with a different script.
     */
    fun rescripted(checkout: Checkout, relPath: String, origin: Path): Boolean

    /**
     * Returns true if writing [changed] relative to the checkout could change the result of [outdated], [failedSync],
     * [standingSync] or [rescripted] for [relPath]. Return false only if the worker can rule out all three possibilities.
     *
     * - A sync of a build containing [relPath] reads the file.
     * - The file determines which builds or modules the checkout contains.
     * - The file belongs to the worker.
     */
    fun resyncs(checkout: Checkout, relPath: String, changed: String): Boolean

    /**
     * Returns the compile classpath for [sources] in [module], or null if no worktree has built a lint model that covers those
     * sources.
     *
     * @param sources the source set directory relative to the module, such as `src/testFixtures`
     */
    fun classpath(checkout: Checkout, module: String, sources: String): ModuleClasspath?

    /**
     * Returns the classpath recorded at sync time for Kotlin compile task [task] in [module], updated to reflect build
     * outputs for other source sets. Returns null if the sync recorded no classpath for that task.
     */
    fun compiled(checkout: Checkout, module: String, task: String): ModuleClasspath?

    /**
     * Returns the compile classpath for [sources] in [module] for a non-default [variant], or null if the build information can't distinguish it
     * from the default variant.
     */
    fun classpath(checkout: Checkout, module: String, sources: String, variant: String): ModuleClasspath?

    /**
     * Refreshes the compile classpath for [sources] in [module] so the next lookup reflects what's on disk. Otherwise, the
     * cache may still hold the classpath from before a build started rewriting it. If [task] is set, also refreshes the
     * classpath read from that compile task during sync. Each classpath is refreshed only once per span of work.
     */
    fun reread(checkout: Checkout, module: String, sources: String, task: String?)

    /** Returns the compile classpaths for [sources] in [module] for the variants requested by commands in this checkout. */
    fun asked(checkout: Checkout, module: String, sources: String): List<ModuleClasspath>

    /**
     * Returns true if a Gradle build is known to be running in the checkout. Some builds can go undetected, including
     * the worker's own sync.
     */
    fun building(checkout: Checkout): Boolean

    /**
     * Returns the artifact built at [relPath] in this checkout, or the most recently built copy from another worktree of the same
     * repository if it's missing.
     */
    fun built(checkout: Checkout, relPath: String): Path?

    /**
     * Returns an immutable snapshot of the build output [jar], or null if [jar] is incomplete. Tools can keep the snapshot
     * open across builds without seeing partial writes or changes. Request it again in each plan. The worker deletes
     * snapshots it hasn't returned for a day.
     */
    fun whole(jar: Path): Path?

    /**
     * Resolves the jar [paths] reported by the sync of [checkout]. Uses Gradle's cache for downloaded jars and [whole] to
     * copy each jar that [built] finds in the repository.
     */
    fun jars(checkout: Checkout, paths: List<String>): Jars

    /**
     * Returns paths relative to [checkout] for files that still exist and differ from the checked-out commit according to
     * Git. Returns an empty list if Git cannot determine which files changed.
     */
    fun differing(checkout: Checkout): List<String>

    /**
     * Returns all files at or under [path] with their last modification times in epoch milliseconds, or an empty list if
     * [path] doesn't exist. Reads the listing once per span and on every request outside a span. There is no time-based
     * cache.
     */
    fun written(path: Path): List<Pair<Path, Long>>

    /** Returns the result of [written] for each of [paths] in input order. Paths the current span hasn't read yet may be scanned in parallel. */
    fun written(paths: List<Path>): List<List<Pair<Path, Long>>> =
        paths.map(::written)

    /**
     * Returns the latest modification time of the code generation inputs for the module at [directory], in epoch
     * milliseconds, or 0 if there are no inputs. Inputs include the build scripts and all directories and non-Kotlin files
     * under `src`. If [written] has already scanned the module's `src` during this span of work, the result uses that
     * scan.
     */
    fun generatedFrom(directory: Path): Long
}

/** A snapshot of the checkout's static analysis configuration from a single sync. File paths are relative to the checkout. */
interface Synced {
    /**
     * Whether Git failed to list the checkout's Gradle builds and no previous listing is available. Project lookups then
     * fail for every file, even files that belong to a project.
     */
    val unlisted: Boolean

    /** Applies [pick] to the synced projects containing [relPath], nearest first, and returns the first non-null result. */
    fun <T : Any> nearest(relPath: String, pick: (ProjectWiring) -> T?): T?

    /** Returns the nearest synced project whose directory contains [relPath], or null if none does. */
    fun owner(relPath: String): ProjectWiring?

    /** Returns the value shared under [id] by the project sections for sync reader [section], as parsed by its [SectionParser]. */
    fun shared(section: String, id: String): Any?

    /**
     * Returns true if writing [changed] relative to the checkout could change the result of [nearest] or [owner] for
     * [relPath]. This applies to build scripts used to sync a project containing [relPath].
     */
    fun reads(relPath: String, changed: String): Boolean
}

/**
 * Returns a skip plan when no worktree has built the artifact the sync reported at [relPath]. The message names the Gradle
 * task that builds it or says the sync found no such task.
 */
fun Synced.unbuilt(code: String, relPath: String): Plan.Skip {
    val task = nearest(relPath) { project -> project.builders[relPath]?.let { it + project.elsewhere } }
    val next = task?.let { "$it builds it" } ?: "the sync named no task that builds it"
    return Plan.Skip(code, "no worktree has built $relPath ($next)", listOfNotNull(task))
}

/** Isolated class loaders for analyzer tool halves, each with one tool's jars. */
interface ToolHalves {
    /** The installation directory for tool half jars and the libraries they compile against. */
    val directory: Path

    /**
     * Returns a pool of class loaders for tool halves that accept [settings]. Each loader can see only the JDK, the tool
     * half contract, the package containing [settings] and its own jars.
     */
    fun <S : Any> pool(settings: Class<S>): ToolPool<S>
}

/**
 * A pool with one class loader per tool classpath. Each loader creates one tool half per [user] on first use, using the
 * implementation registered in its jars' `META-INF/services`.
 *
 * When the pool exceeds its limit, it closes the least recently used loaders and their tool halves once they're no longer in
 * use.
 */
interface ToolPool<S : Any> {
    /**
     * Returns the result of [call] on the tool half for [user] in the loader for [classpath]. The loader stays open
     * throughout [call]. Its key, [name], must identify the current versions of the jars.
     */
    fun <T> ask(user: String, name: String, classpath: List<Path>, call: (ToolHalf<S>) -> T): T

    /** Returns the results of [call] on each tool half created for [user], starting with the least recently used loader. */
    fun <T : Any> askCreated(user: String, call: (ToolHalf<S>) -> T): List<T>
}

/** Directories and file trees for analyzer output. */
interface Scratch {
    /** A directory for files that can be regenerated and reused across worker runs. */
    val cache: Path

    /** A directory for files needed only by the current worker. */
    val temporary: Path

    /** An existing empty directory. */
    val empty: Path

    /**
     * Writes [content] to [relPath] in a temporary tree, calls [block] with the file's path and returns its result. Deletes
     * the tree afterward.
     */
    fun <T> copy(relPath: String, content: String, block: (Path) -> T): T

    /**
     * Calls [block] with exclusive access to the tree for [key] and returns its result. The tree contains [content] at
     * [relPath]. Unchanged files aren't rewritten. Only the file under analysis is removed afterward, leaving the rest of the
     * tree for reuse.
     */
    fun <T> kept(key: String, relPath: String, content: String, block: (KeptTree) -> T): T

    /** Deletes the tree for [key] unless it's in use. */
    fun release(key: String)

    /** Deletes cached trees that have been unused for the configured idle period. */
    fun trim()
}

/**
 * A file tree kept for one classpath. The file under analysis keeps its repository-relative path so globs and baselines match as
 * they do in the checkout. The tree also holds files the run writes or copies into it.
 */
interface KeptTree {
    /** The tree's root directory. */
    val root: Path

    /** The file under analysis. */
    val file: Path

    /**
     * Writes [text] to [relPath] under the tree root and returns the file's path. Skips the write
     * if the previous call wrote the same text there.
     */
    fun write(relPath: String, text: String): Path

    /**
     * Copies [source] to [relPath] under the tree root if it's new or changed and returns the destination path. If the source is
     * missing, removes the copy and returns null.
     */
    fun mirror(source: Path, relPath: String): Path?

    /**
     * Deletes all files under [directory] except the file under analysis and the files in [kept]. All paths are relative to
     * the tree root.
     */
    fun keep(directory: String, kept: Collection<String>)
}

/**
 * A command's exit status and output.
 *
 * @property exit the exit code, or [TIMED_OUT] if the command was terminated
 * @property output the command's standard output
 * @property errors the command's standard error, if requested
 */
class Printed(
    val exit: Int,
    val output: ByteArray,
    val errors: String
)

/** The exit code for a command terminated after a timeout. */
const val TIMED_OUT = -1

/** A runner for external commands with a timeout per command. */
interface Processes {
    /**
     * Runs [command] in [directory] with [input] on stdin and captures stderr. If the command hasn't both exited and closed
     * its output within [limit], terminates it and its descendants.
     *
     * @throws java.io.IOException if the command fails to start
     */
    fun run(command: List<String>, directory: Path, input: ByteArray, limit: Duration): Printed
}

/** Limits set at worker startup. */
interface Limits {
    /** The maximum number of compiler sessions each type-aware analyzer keeps open, one per module classpath. */
    val sessions: Int
}
