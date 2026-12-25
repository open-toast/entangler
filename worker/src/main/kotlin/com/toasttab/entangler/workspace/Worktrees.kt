package com.toasttab.entangler.workspace

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText

internal class Repo(
    val main: Path
) {
    private val listed = Fresh<Path, List<Path>>(CHECKOUTS)

    fun checkouts(): List<Path> =
        listed.get(main) {
            listOf(main) +
                main.resolve(".git/worktrees").takeIf { it.isDirectory() }?.listDirectoryEntries().orEmpty().mapNotNull { entry ->
                    entry.resolve("gitdir").takeIf {
                        it.isRegularFile()
                    }?.readText()?.trim()?.let { Path.of(it).parent }?.takeIf { it.isDirectory() }
                }
        }
}

internal class Worktree(
    val root: Path,
    val repo: Repo
) {
    private val modules = Fresh<String, String>(FRESH)

    fun buildRoots(): List<Path> =
        listOf(root) + repo.checkouts().filter { it != root }

    fun moduleOf(relPath: String): String? =
        modules.get(relPath.substringBeforeLast('/', "")) { start ->
            var directory = start
            while (directory.isNotEmpty() && !root.resolve("$directory/build.gradle.kts").exists() &&
                !root.resolve("$directory/build.gradle").exists()
            ) {
                directory = directory.substringBeforeLast('/', "")
            }
            directory
        }.ifEmpty { null }
}

internal class Worktrees {
    private val repos = ConcurrentHashMap<Path, Repo>()
    private val byRoot = ConcurrentHashMap<Path, Worktree>()
    private val roots = Fresh<Path, Path>(FRESH)

    fun repos(): List<Repo> =
        repos.values.sortedBy { it.main }

    fun find(file: Path): Pair<Worktree, String>? {
        val absolute = file.toAbsolutePath().normalize()
        val worktree = at(absolute.parent ?: return null) ?: return null
        val relPath = worktree.root.relativize(absolute).toString()
        if ("/build/" in "/$relPath") {
            return null
        }
        return worktree to relPath
    }

    fun at(directory: Path): Worktree? =
        roots.get(directory.toAbsolutePath().normalize(), ::checkout).takeIf { it != NOWHERE }?.let(::worktree)

    fun concerned(command: String, directory: Path?): List<Worktree> {
        val expanded = command.replace("~/", "$USER_HOME/").replace("\$HOME/", "$USER_HOME/")
        val named = PATHS.findAll(expanded).mapNotNull { path -> runCatching { at(Path.of(path.value)) }.getOrNull() }.distinct().toList()
        if (named.isNotEmpty() || directory == null) {
            return named
        }
        val into = CHANGE.find(expanded)?.groupValues?.get(1)?.trim('"', '\'')
        if (into != null && SHELL_ONLY.containsMatchIn(into)) {
            return emptyList()
        }
        return listOfNotNull(runCatching { at(if (into == null) directory else directory.resolve(into)) }.getOrNull())
    }

    private fun checkout(start: Path): Path {
        var directory: Path? = start
        while (directory != null && !directory.resolve(".git").exists()) {
            directory = directory.parent
        }
        return directory?.takeIf { it.resolve(WRAPPER).exists() } ?: NOWHERE
    }

    private fun worktree(root: Path): Worktree =
        byRoot.computeIfAbsent(root) {
            val marker = root.resolve(".git")
            val gitDirectory = if (marker.isDirectory()) {
                null
            } else {
                runCatching {
                    marker.readText()
                }.getOrNull()?.substringAfter("gitdir:")?.trim()
            }
            val main = gitDirectory?.takeIf { LINKED in it }?.let { Path.of(it.substringBefore(LINKED)) } ?: root
            Worktree(root, repos.computeIfAbsent(main, ::Repo))
        }
}

private val NOWHERE: Path = Path.of("")
private val USER_HOME: String = System.getProperty("user.home")
private const val LINKED = "/.git/worktrees/"
private val CHECKOUTS = Duration.ofMinutes(1)

private val PATHS = Regex("""(?<![\w./~-])/[^\s'"`;&|()<>$*?\\]+""")

private val CHANGE = Regex("""(?:^|[;&|(])\s*cd\s+([^\s;&|()<>]+)""")

private val SHELL_ONLY = Regex("""^-$|[`$*?\[{~]""")
