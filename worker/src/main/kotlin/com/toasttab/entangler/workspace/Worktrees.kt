package com.toasttab.entangler.workspace

import com.toasttab.entangler.Home
import com.toasttab.entangler.json
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.str
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

internal class Repo(val main: Path, val profile: Profile, private val donorMain: Path) {
    @Volatile
    private var listed: Pair<Long, List<Path>> = 0L to emptyList()

    fun donors(): List<Path> {
        val (at, known) = listed
        if (System.currentTimeMillis() - at < 60_000) {
            return known
        }
        val all = checkouts(donorMain)
        listed = System.currentTimeMillis() to all
        return all
    }

    fun own(): List<Path> =
        checkouts(main)

    private fun checkouts(main: Path): List<Path> =
        listOf(main) +
            main.resolve(".git/worktrees").takeIf { it.isDirectory() }?.listDirectoryEntries().orEmpty().mapNotNull { entry ->
                entry.resolve("gitdir").takeIf { it.isRegularFile() }?.readText()?.trim()?.let { Path.of(it).parent }?.takeIf { it.isDirectory() }
            }
}

internal class Worktree(val root: Path, val repo: Repo) {
    val profile: Profile = repo.profile

    fun buildRoots(): List<Path> =
        listOf(root) + repo.donors().filter { it != root }

    fun moduleOf(relPath: String): String? {
        var directory = relPath.substringBeforeLast('/', "")
        while (directory.isNotEmpty()) {
            if (root.resolve("$directory/build.gradle.kts").exists() || root.resolve("$directory/build.gradle").exists()) {
                return directory
            }
            directory = directory.substringBeforeLast('/', "")
        }
        return null
    }
}

internal class Worktrees(private val home: Home) {
    private val byRoot = ConcurrentHashMap<Path, Worktree>()

    @Volatile
    private var loaded: Pair<String, List<Repo>> = "" to emptyList()

    fun repos(): List<Repo> {
        val file = home.repos
        val stamp = if (file.exists()) "${Files.getLastModifiedTime(file).toMillis()}:${Files.size(file)}" else ""
        val (known, repos) = loaded
        if (stamp == known) {
            return repos
        }
        val entries = if (stamp.isEmpty()) emptyList() else (runCatching { json.parseToJsonElement(file.readText()) }.getOrNull() as? JsonArray).orEmpty()
        val parsed =
            entries.filterIsInstance<JsonObject>().mapNotNull { entry ->
                val root = entry.str("root")?.let(Path::of) ?: return@mapNotNull null
                val profile = home.profiles.resolve("${entry.str("profile")}.json").takeIf { it.exists() }?.let { parseObject(it.readText()) } ?: return@mapNotNull null
                Repo(root, Profile(profile), entry.str("donorsFrom")?.let(Path::of) ?: root)
            }
        byRoot.clear()
        loaded = stamp to parsed
        return parsed
    }

    fun find(file: Path): Pair<Worktree, String>? {
        val absolute = file.toAbsolutePath().normalize()
        var directory = absolute.parent
        while (directory != null) {
            val marker = directory.resolve(".git")
            if (marker.exists()) {
                val worktree = worktree(directory, marker) ?: return null
                val relPath = directory.relativize(absolute).toString()
                if (worktree.profile.exclude.any { relPath.startsWith(it) } || "/build/" in "/$relPath") {
                    return null
                }
                return worktree to relPath
            }
            directory = directory.parent
        }
        return null
    }

    fun at(directory: Path): Worktree? =
        find(directory.resolve("probe"))?.first

    private fun worktree(root: Path, marker: Path): Worktree? {
        val repos = repos()
        byRoot[root]?.let { return it }
        val main =
            if (marker.isDirectory()) {
                root
            } else {
                val gitDir = marker.readText().substringAfter("gitdir:").trim()
                Path.of(gitDir.substringBefore("/.git/worktrees/"))
            }
        val repo = repos.firstOrNull { it.main == main } ?: return null
        return Worktree(root, repo).also { byRoot[root] = it }
    }
}
