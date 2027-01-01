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

import com.toasttab.entangler.RUNTIME
import com.toasttab.entangler.Span
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.isResource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readBytes
import kotlin.io.path.readText

internal class TreeState(
    val commit: String?,
    val present: List<String>,
    val whole: Boolean
)

internal class Commit(
    val id: String,
    val files: List<String>
)

internal class BranchChanges(
    val base: String,
    val files: List<String>
)

internal class Survey(
    val commit: String?,
    val changed: Map<String, String?>,
    val modified: Map<String, FileTime>,
    val differing: Set<String>,
    val unknown: Set<String>,
    val lost: Boolean = false,
) {
    val whole = changed.size < MAX_DISCOVERED
}

internal fun isSource(relPath: String): Boolean =
    SOURCE_SUFFIXES.any(relPath::endsWith) || isResource(relPath)

internal fun isTaken(relPath: String): Boolean =
    isSource(relPath) || relPath.substringAfterLast('/') == MANIFEST_NAME

internal fun readSource(file: Path): String? =
    runCatching { file.takeIf { Files.isRegularFile(it) && Files.size(it) <= MAX_FILE_BYTES }?.readText() }.getOrNull()

/**
 * Keep the two Git calls separate. Asking for all untracked files in the status call makes Git walk the whole tree instead
 * of using its untracked cache.
 */
internal fun readTreeState(root: Path): TreeState? {
    val status = git(root, listOf("status", "--porcelain=v2", "--branch", "--no-renames", "--untracked-files=normal", "-z")) ?: return null
    val present = mutableListOf<String>()
    val directories = mutableListOf<String>()
    var commit: String? = null
    for (record in status.split(NUL)) {
        val fieldsBeforePath = record.firstOrNull()?.let(FIELDS_BEFORE_PATH::get)
        if (fieldsBeforePath == null) {
            if (record.startsWith(COMMIT_HEADER)) {
                commit = record.removePrefix(COMMIT_HEADER).takeIf(COMMIT_ID::matches)
            }
            continue
        }
        val path = record.split(' ', limit = fieldsBeforePath + 1).getOrNull(fieldsBeforePath) ?: continue
        if (path.endsWith('/')) {
            directories += path
            continue
        }
        if (record[0] == UNTRACKED || 'D' !in record.substring(2, 4)) {
            present += path
        }
    }
    val inside =
        if (directories.isEmpty()) {
            emptyList()
        } else {
            (git(root, listOf("ls-files", "--others", "--exclude-standard", "-z", "--") + directories) ?: return null)
                .split(NUL)
                .filter(String::isNotEmpty)
        }
    return TreeState(commit, present + inside.take(UNTRACKED_LIMIT), inside.size <= UNTRACKED_LIMIT)
}

internal fun gitDirectory(root: Path): Path? {
    val dotGit = root.resolve(".git")
    return when {
        Files.isDirectory(dotGit) -> dotGit

        Files.isRegularFile(dotGit) ->
            runCatching { Files.readAllLines(dotGit) }
                .getOrDefault(emptyList())
                .firstOrNull { it.startsWith(GIT_DIRECTORY) }
                ?.removePrefix(GIT_DIRECTORY)
                ?.trim()
                ?.let { root.resolve(it).normalize() }

        else -> null
    }
}

internal fun operationUnderWay(root: Path): Boolean =
    gitDirectory(root)?.let { directory -> UNFINISHED.any { Files.exists(directory.resolve(it)) } } == true

internal fun rewriting(root: Path): Boolean =
    gitDirectory(root)?.let { Files.exists(it.resolve(INDEX_LOCK)) } == true

internal class Differing(
    val stamps: Map<String, FileTime>,
    val whole: Boolean,
    val contents: Map<String, String>,
)

internal class Looking(
    val entry: (root: Path) -> Differing?,
    val survey: (root: Path, since: String?, entered: FileTime, differed: Differing?, seen: Map<String, FileTime>) -> Survey?,
    val committed: (root: Path, revision: String, paths: List<String>) -> Map<String, String>?,
    val deleted: (root: Path, base: String) -> List<String>?,
    val head: (root: Path) -> String?,
)

internal fun readDiffering(root: Path): Differing? =
    runCatching {
        readTreeState(root)?.let { tree ->
            val stamps = tree.present.filter(::isTaken).associateWith { Files.getLastModifiedTime(root.resolve(it)) }
            var kept = 0L
            val contents =
                stamps.entries.mapNotNull { (relPath, stamp) ->
                    val file = root.resolve(relPath)
                    readSource(file)
                        ?.takeIf { kept + it.length <= KEPT_CHARACTERS && runCatching { Files.getLastModifiedTime(file) }.getOrNull() == stamp }
                        ?.also { kept += it.length }
                        ?.let { relPath to it }
                }
            Differing(stamps, tree.whole, contents.toMap())
        }
    }.getOrNull()

internal fun readSurvey(root: Path, since: String?, entered: FileTime, differed: Differing?, seen: Map<String, FileTime>): Survey? =
    readSurvey(root, since, entered, differed, seen, GIT)

internal fun readSurvey(root: Path, since: String?, entered: FileTime, differed: Differing?, seen: Map<String, FileTime>, git: Git,): Survey? {
    val survey =
        runCatching {
            if (operationUnderWay(root)) {
                return null
            }
            val tree = readTreeState(root) ?: return null
            val then = if (since == UNREAD_HEAD) tree.commit?.let { readHeadThen(root, entered, it, git) ?: return null } else null
            val from = if (since == UNREAD_HEAD) then?.commit else since
            val made = from != null && tree.commit != null && tree.commit != from
            val commits = if (made) readCommitsSince(root, from, git) ?: return null else emptyList()
            val changed = linkedMapOf<String, String?>()
            val modified = mutableMapOf<String, FileTime>()
            val unknown = mutableSetOf<String>()
            var passed = true
            for ((files, revision, present) in commits.map { Triple(it.files, "${it.id}^", false) } + Triple(tree.present, "HEAD", true)) {
                val fresh =
                    files.filter { isTaken(it) && it !in changed }.mapNotNull { relPath ->
                        val written = runCatching { Files.getLastModifiedTime(root.resolve(relPath)) }.getOrNull()
                        val after = seen[relPath]
                        val counts =
                            when {
                                written == null -> false
                                after != null -> written > after
                                !present -> true
                                else -> differed.touched(relPath, written, entered)
                            }
                        written?.takeIf { counts }?.let { relPath to it }
                    }
                val taken = fresh.take(MAX_DISCOVERED - changed.size)
                val before = readCommitted(root, revision, taken.map { it.first }, git) ?: return null
                taken.forEach { (relPath, written) ->
                    val committed = before[relPath]
                    when {
                        differed == null || (!differed.whole && committed == null && relPath !in differed.stamps) -> {
                            changed[relPath] = null
                            unknown += relPath
                        }

                        relPath in differed.stamps -> {
                            val kept = differed.contents[relPath]?.takeIf { differed.stamps.getValue(relPath) <= entered }
                            changed[relPath] = kept
                            if (kept == null) {
                                unknown += relPath
                            }
                        }

                        else -> changed[relPath] = committed
                    }
                    modified[relPath] = written
                }
                passed = passed && (present || taken.size == fresh.size)
            }
            Survey(tree.commit.takeIf { passed } ?: from, changed, modified, tree.present.toSet(), unknown, then?.told == false)
        }
    return survey.getOrNull()
}

/**
 * The session can edit [relPath] after [entered] but before the initial scan reads its timestamp. In that case [written]
 * matches the scan even though the session changed the file.
 */
private fun Differing?.touched(relPath: String, written: FileTime, entered: FileTime): Boolean {
    val then = this?.stamps?.get(relPath)
    return when {
        then != null -> written != then || written > entered
        this?.whole == true -> true
        else -> written > entered
    }
}

internal fun readHead(root: Path): String? =
    readHead(root, GIT)

internal fun readHead(root: Path, git: Git): String? {
    val said = git.said(root, listOf("rev-parse", "--verify", "--quiet", "HEAD")) ?: return UNREAD_HEAD
    return when (said.exit) {
        0 -> said.output.toString(Charsets.UTF_8).trim().takeIf(COMMIT_ID::matches) ?: UNREAD_HEAD
        1 -> null
        else -> UNREAD_HEAD
    }
}

internal class HeadThen(
    val commit: String,
    val told: Boolean
)

/**
 * Within a second of [then], the reflog and file system clocks can disagree about whether HEAD moved before or after the
 * file changed.
 */
internal fun readHeadThen(root: Path, then: FileTime, now: String, git: Git): HeadThen? {
    val record = git.answered(root, listOf("reflog", "show", "--date=unix", "--format=%H %gd", "HEAD")) ?: return null
    val second = then.toInstant().epochSecond
    val moves =
        record.lines().filter(String::isNotEmpty).map { move ->
            val at = MOVED_AT.find(move.substringAfter(' '))?.groupValues?.get(1)?.toLongOrNull() ?: return HeadThen(now, false)
            move.substringBefore(' ') to at
        }
    val ordered = moves.zipWithNext().all { (later, earlier) -> later.second >= earlier.second }
    val near = moves.any { (_, at) -> at in second - 1..second + 1 }
    val before = moves.firstOrNull { (_, at) -> at < second }?.first
    return if (ordered && !near && before != null) HeadThen(before, true) else HeadThen(now, false)
}

internal fun readCommitsSince(root: Path, since: String, git: Git): List<Commit>? {
    val moves = git.answered(root, listOf("reflog", "show", "--format=%H %gs", "HEAD"))?.lines()?.filter(String::isNotEmpty) ?: return null
    val after = moves.takeWhile { !it.startsWith(since) }
    if (after.size == moves.size) {
        return emptyList()
    }
    return after.filter { move -> COMMIT_MOVES.any(move.substringAfter(' ')::startsWith) }.reversed().map { move ->
        val id = move.substringBefore(' ')
        val files =
            git.answered(root, listOf("diff-tree", "--no-commit-id", "--name-only", "--no-renames", "--diff-filter=d", "-r", "-z", id))
                ?: return null
        Commit(id, files.split(NUL).filter(String::isNotEmpty))
    }
}

internal fun readBranchChanges(root: Path, tree: TreeState): BranchChanges? {
    val upstream = git(root, listOf("symbolic-ref", "--quiet", "refs/remotes/origin/HEAD"))?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val base = git(root, listOf("merge-base", "HEAD", upstream))?.trim()?.takeIf(COMMIT_ID::matches) ?: return null
    val committed = git(root, listOf("diff", "--name-only", "--no-renames", "--diff-filter=d", "-z", base, "HEAD")) ?: return null
    return BranchChanges(base, (committed.split(NUL).filter(String::isNotEmpty) + tree.present).distinct())
}

internal fun readBaselineChanges(root: Path, base: String, baseline: String, about: (String) -> List<String>): Set<String>? {
    val diff = git(root, listOf("diff", "--unified=0", "--no-renames", base, "--", baseline)) ?: return null
    return diff
        .lineSequence()
        .filter { (it.startsWith("+") || it.startsWith("-")) && !it.startsWith("+++") && !it.startsWith("---") }
        .flatMap { line -> about(line).map { it.substringAfterLast('/') } }
        .toSet()
}

internal fun readDeleted(root: Path, base: String): List<String>? =
    git(root, listOf("diff", "--name-only", "--no-renames", "--diff-filter=D", "-z", base))?.split(NUL)?.filter(String::isNotEmpty)

/**
 * Check the tree before treating a path as absent. When Git cannot read a blob, `cat-file --batch` can give the same answer
 * as for a missing path.
 */
internal fun readCommitted(root: Path, revision: String, paths: List<String>): Map<String, String>? =
    readCommitted(root, revision, paths, GIT)

internal fun readCommitted(root: Path, revision: String, paths: List<String>, git: Git): Map<String, String>? {
    if (paths.isEmpty()) {
        return emptyMap()
    }
    val requests = paths.joinToString("") { "$revision:$it\n" }.toByteArray()
    val contents =
        git.said(root, listOf("cat-file", "--batch"), requests)?.takeIf { it.exit == 0 }?.let { committed(it.output, paths) } ?: return null
    val unread = paths - contents.keys
    if (unread.isEmpty()) {
        return contents
    }
    val listed = git.answered(root, listOf("--literal-pathspecs", "ls-tree", "-z", revision, "--") + unread) ?: return null
    val blobs = listed.split(NUL).filter { " blob " in it.substringBefore('\t') }.map { it.substringAfter('\t') }
    return contents.takeIf { blobs.none(unread::contains) }
}

private fun committed(output: ByteArray, paths: List<String>): Map<String, String> {
    val contents = mutableMapOf<String, String>()
    var position = 0
    for (path in paths) {
        val lineEnd = (position until output.size).firstOrNull { output[it] == LINE_FEED } ?: break
        val header = String(output, position, lineEnd - position, Charsets.UTF_8)
        position = lineEnd + 1
        if (header.endsWith(" missing")) {
            continue
        }
        val (_, type, bytes) = header.split(' ')
        if (type == "blob") {
            contents[path] = String(output, position, bytes.toInt(), Charsets.UTF_8)
        }
        position += bytes.toInt() + 1
    }
    return contents
}

internal fun interface Git {
    fun run(root: Path, arguments: List<String>, environment: Map<String, String>, input: ByteArray?): Printed
}

internal val GIT =
    Git { root, arguments, environment, input ->
        execute(listOf("git", "-C", root.toString(), "--no-optional-locks") + arguments, null, environment, input, GIT_LIMIT, errors = false)
    }

internal fun Git.said(root: Path, arguments: List<String>, input: ByteArray? = null, environment: Map<String, String> = emptyMap()): Printed? =
    try {
        run(root, arguments, environment, input).takeIf { it.exit != TIMED_OUT }
    } catch (_: IOException) {
        null
    }

private fun Git.answered(root: Path, arguments: List<String>): String? =
    said(root, arguments)?.takeIf { it.exit == 0 }?.output?.toString(Charsets.UTF_8)

internal const val UNREAD_HEAD = "unread"

internal fun git(root: Path, arguments: List<String>, environment: Map<String, String> = emptyMap()): String? =
    run(root, arguments, environment, null)?.toString(Charsets.UTF_8)

private fun run(root: Path, arguments: List<String>, environment: Map<String, String>, input: ByteArray?): ByteArray? =
    output(listOf("git", "-C", root.toString(), "--no-optional-locks") + arguments, environment, input, GIT_LIMIT)

internal fun output(command: List<String>, environment: Map<String, String>, input: ByteArray?, limit: Duration): ByteArray? =
    runCatching { execute(command, null, environment, input, limit, errors = false).takeIf { it.exit == 0 }?.output }.getOrNull()

/**
 * A child can keep a pipe open after [command] exits, leaving the reader waiting for EOF. A temporary file lets the reader
 * finish without waiting for the child.
 */
internal fun execute(
    command: List<String>,
    directory: Path?,
    environment: Map<String, String>,
    input: ByteArray?,
    limit: Duration,
    errors: Boolean,
): Printed {
    val printed = Files.createTempFile(OUTPUTS, "command", ".out")
    val said = if (errors) Files.createTempFile(OUTPUTS, "command", ".err") else null
    try {
        val builder = ProcessBuilder(command).directory(directory?.toFile()).redirectOutput(printed.toFile())
        builder.redirectError(said?.let { ProcessBuilder.Redirect.to(it.toFile()) } ?: ProcessBuilder.Redirect.DISCARD)
        if (input == null) {
            builder.redirectInput(ProcessBuilder.Redirect.from(NOTHING))
        }
        builder.environment() += environment
        if (command.firstOrNull() == GIT_COMMAND) {
            Span.current()?.count(GIT_STARTED)
        }
        val process = builder.start()
        try {
            if (input != null) {
                PIPES.execute {
                    try {
                        process.outputStream.use { it.write(input) }
                    } catch (_: IOException) {
                    }
                }
            }
            if (!process.waitFor(limit.toNanos(), TimeUnit.NANOSECONDS)) {
                return Printed(TIMED_OUT, ByteArray(0), "")
            }
            return Printed(process.exitValue(), printed.readBytes(), said?.readText().orEmpty())
        } finally {
            if (process.isAlive) {
                process.descendants().forEach(ProcessHandle::destroyForcibly)
                process.destroyForcibly()
            }
        }
    } finally {
        printed.deleteIfExists()
        said?.deleteIfExists()
    }
}

private val OUTPUTS: Path by lazy {
    val runtime = System.getenv(RUNTIME)?.takeIf(String::isNotEmpty)?.let(Path::of) ?: Path.of(System.getProperty("java.io.tmpdir"))
    runtime.resolve("commands").createDirectories()
}

internal val NOTHING = File("/dev/null")

internal const val GIT_STARTED = "git started"
private const val GIT_COMMAND = "git"
private val PIPES = Executors.newVirtualThreadPerTaskExecutor()
private val GIT_LIMIT = Duration.ofSeconds(10)

internal const val NUL = '\u0000'
private const val LINE_FEED: Byte = 10
private const val UNTRACKED_LIMIT = 5_000
private const val MAX_DISCOVERED = 40

private const val KEPT_CHARACTERS = 8_000_000L
private const val MAX_FILE_BYTES = 1_000_000L
private const val MANIFEST_NAME = "AndroidManifest.xml"
private val SOURCE_SUFFIXES = listOf(KOTLIN, ".kts", ".java", ".proto", ".toml", ".gradle")
private const val UNTRACKED = '?'
private const val COMMIT_HEADER = "# branch.oid "
private const val GIT_DIRECTORY = "gitdir: "
private const val INDEX_LOCK = "index.lock"
private val UNFINISHED = listOf("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply")
private val COMMIT_ID = Regex("[a-f0-9]{40,64}")
private val MOVED_AT = Regex("""^HEAD@\{(\d+)}$""")
private val COMMIT_MOVES = listOf("commit", "cherry-pick")

private val FIELDS_BEFORE_PATH = mapOf('1' to 8, 'u' to 10, UNTRACKED to 1)
