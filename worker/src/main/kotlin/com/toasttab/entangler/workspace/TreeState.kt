package com.toasttab.entangler.workspace

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText

internal class TreeState(
    val commit: String?,
    val present: List<String>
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
    val modified: Map<String, FileTime>
)

internal fun isSource(relPath: String): Boolean =
    SOURCE_SUFFIXES.any(relPath::endsWith)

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
    if (directories.isNotEmpty()) {
        val inside = git(root, listOf("ls-files", "--others", "--exclude-standard", "-z", "--") + directories) ?: return null
        present += inside.split(NUL).filter(String::isNotEmpty).take(UNTRACKED_LIMIT)
    }
    return TreeState(commit, present)
}

internal fun gitDirectory(root: Path): Path? {
    val dotGit = root.resolve(".git")
    return when {
        Files.isDirectory(dotGit) -> dotGit

        Files.isRegularFile(dotGit) ->
            runCatching { Files.readAllLines(dotGit) }.getOrDefault(emptyList())
                .firstOrNull { it.startsWith(GIT_DIRECTORY) }?.removePrefix(GIT_DIRECTORY)?.trim()?.let { root.resolve(it).normalize() }

        else -> null
    }
}

internal fun operationUnderWay(root: Path): Boolean =
    gitDirectory(root)?.let { directory -> UNFINISHED.any { Files.exists(directory.resolve(it)) } } == true

internal fun readSurvey(root: Path, since: String?, entered: FileTime, seen: Map<String, FileTime>): Survey? =
    runCatching {
        if (operationUnderWay(root)) {
            return null
        }
        val tree = readTreeState(root) ?: return null
        val changed = linkedMapOf<String, String?>()
        if (since != null && tree.commit != null && tree.commit != since) {
            for (commit in readCommitsSince(root, since)) {
                val sources = commit.files.filter { isSource(it) && it !in changed }.take(MAX_DISCOVERED - changed.size)
                val before = readCommitted(root, "${commit.id}^", sources)
                sources.forEach { changed[it] = before[it] }
            }
        }
        val modified =
            tree.present.asSequence().filter { isSource(it) && it !in changed }.mapNotNull { relPath ->
                val written = runCatching { Files.getLastModifiedTime(root.resolve(relPath)) }.getOrNull()
                written?.takeIf { it > (seen[relPath] ?: entered) }?.let { relPath to it }
            }.take(MAX_DISCOVERED - changed.size).toMap()
        val committed = readCommitted(root, "HEAD", modified.keys.toList())
        modified.keys.forEach { changed[it] = committed[it] }
        Survey(tree.commit, changed, modified)
    }.getOrNull()

internal fun readHead(root: Path): String? =
    git(root, listOf("rev-parse", "--verify", "--quiet", "HEAD"))?.trim()?.takeIf(COMMIT_ID::matches)

internal fun readCommitsSince(root: Path, since: String): List<Commit> {
    val moves = git(
        root,
        listOf("reflog", "show", "-n", REFLOG_LIMIT.toString(), "--format=%H %gs", "HEAD")
    )?.lines().orEmpty().filter(String::isNotEmpty)
    val after = moves.takeWhile { !it.startsWith(since) }
    if (after.size == moves.size) {
        return emptyList()
    }
    return after.filter { move -> COMMIT_MOVES.any(move.substringAfter(' ')::startsWith) }.reversed().map { move ->
        val id = move.substringBefore(' ')
        val files = git(root, listOf("diff-tree", "--no-commit-id", "--name-only", "--no-renames", "--diff-filter=d", "-r", "-z", id))
        Commit(id, files.orEmpty().split(NUL).filter(String::isNotEmpty))
    }
}

internal fun readBranchChanges(root: Path, tree: TreeState): BranchChanges? {
    val upstream = git(root, listOf("symbolic-ref", "--quiet", "refs/remotes/origin/HEAD"))?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val base = git(root, listOf("merge-base", "HEAD", upstream))?.trim()?.takeIf(COMMIT_ID::matches) ?: return null
    val committed = git(root, listOf("diff", "--name-only", "--no-renames", "--diff-filter=d", "-z", base, "HEAD")) ?: return null
    return BranchChanges(base, (committed.split(NUL).filter(String::isNotEmpty) + tree.present).distinct())
}

internal fun readCommitted(root: Path, revision: String, paths: List<String>): Map<String, String> {
    if (paths.isEmpty()) {
        return emptyMap()
    }
    val requests = paths.joinToString("") { "$revision:$it\n" }.toByteArray()
    return run(root, listOf("cat-file", "--batch"), emptyMap(), requests)?.let { committed(it, paths) }.orEmpty()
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

internal fun git(root: Path, arguments: List<String>, environment: Map<String, String> = emptyMap()): String? =
    run(root, arguments, environment, null)?.toString(Charsets.UTF_8)

private fun run(root: Path, arguments: List<String>, environment: Map<String, String>, input: ByteArray?): ByteArray? =
    runCatching {
        val builder = ProcessBuilder(
            listOf("git", "-C", root.toString(), "--no-optional-locks") + arguments
        ).redirectError(ProcessBuilder.Redirect.DISCARD)
        if (input == null) {
            builder.redirectInput(ProcessBuilder.Redirect.from(NOTHING))
        }
        builder.environment() += environment
        val process = builder.start()
        if (input != null) {
            PIPES.execute {
                try {
                    process.outputStream.use { it.write(input) }
                } catch (_: IOException) {
                }
            }
        }
        val output = CompletableFuture.supplyAsync({ process.inputStream.readAllBytes() }, PIPES)
        if (process.waitFor(GIT_LIMIT.toSeconds(), TimeUnit.SECONDS)) {
            output.get().takeIf { process.exitValue() == 0 }
        } else {
            process.destroyForcibly()
            null
        }
    }.getOrNull()

internal val NOTHING = File("/dev/null")
private val PIPES = Executors.newVirtualThreadPerTaskExecutor()
private val GIT_LIMIT = Duration.ofSeconds(10)

internal const val NUL = '\u0000'
private const val LINE_FEED: Byte = 10
private const val UNTRACKED_LIMIT = 5_000
private const val MAX_DISCOVERED = 40
private const val MAX_FILE_BYTES = 1_000_000L
private val SOURCE_SUFFIXES = listOf(".kt", ".kts", ".java", ".proto", ".toml")
private const val UNTRACKED = '?'
private const val COMMIT_HEADER = "# branch.oid "
private const val GIT_DIRECTORY = "gitdir: "
private val UNFINISHED = listOf("MERGE_HEAD", "CHERRY_PICK_HEAD", "REVERT_HEAD", "rebase-merge", "rebase-apply")
private const val REFLOG_LIMIT = 40
private val COMMIT_ID = Regex("[a-f0-9]{40,64}")
private val COMMIT_MOVES = listOf("commit", "cherry-pick")

private val FIELDS_BEFORE_PATH = mapOf('1' to 8, 'u' to 10, UNTRACKED to 1)
