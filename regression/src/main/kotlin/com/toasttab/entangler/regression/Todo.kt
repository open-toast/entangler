package com.toasttab.entangler.regression

import com.github.ajalt.clikt.core.PrintMessage
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Todo(
    private val installation: Installation
) {
    fun prepare(): Path {
        val sdk = Path.of(sdk())
        if (!sdk.isDirectory()) {
            throw refusal("the to-do app is an Android app: set ANDROID_HOME to an Android SDK")
        }
        val stamp = installation.checkouts.resolve("fixture.sha256")
        val wanted = hash(installation.fixture)
        if (!stamp.exists() || stamp.readText() != wanted) {
            create()
            stamp.writeText(wanted)
        }
        listOf(installation.main, installation.worktree).forEach { it.resolve("local.properties").writeText("sdk.dir=$sdk\n") }
        val built = run(listOf("./gradlew", "--console=plain", "-q") + BUILT, installation.worktree)
        if (built.status != 0) {
            throw refusal("the to-do app did not build:\n" + (built.output + built.errors).takeLast(BUILD_OUTPUT_KEPT))
        }
        succeed(listOf(installation.launcher.toString(), "sync", installation.worktree.toString()))
        return installation.worktree.toRealPath()
    }

    private fun create() {
        val main = installation.main
        delete(installation.checkouts)
        copy(installation.fixture, main)
        git(main, "init", "--quiet", "--initial-branch", "main")
        git(main, "add", "--all")
        git(main, "commit", "--quiet", "--message", "The to-do app")
        git(main, "update-ref", "refs/remotes/origin/main", "HEAD")
        git(main, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
        git(main, "worktree", "add", "--quiet", "-b", "regression", installation.worktree.toString())
    }

    fun mainCheckout(worktree: Path): Path =
        Path.of(succeed(listOf("git", "-C", worktree.toString(), "rev-parse", "--path-format=absolute", "--git-common-dir")).trim()).parent

    fun refuseChanged(worktree: Path) {
        val changed = succeed(listOf("git", "-C", worktree.toString(), "status", "--porcelain")).trim()
        if (changed.isNotEmpty()) {
            throw refusal("$worktree has changes of its own. Use a worktree with none:\n" + changed.take(CHANGES_SHOWN))
        }
        if (worktree.resolve(Scratch.RELATIVE).exists()) {
            throw refusal("${Scratch.RELATIVE} exists already")
        }
    }
}

internal fun hash(directory: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val directories =
        Files.walk(directory).use { paths -> paths.filter { it.isDirectory(LinkOption.NOFOLLOW_LINKS) }.toList() }
    for (parent in directories.sortedBy { it.toString() }) {
        for (file in parent.listDirectoryEntries().filterNot { it.isDirectory() }.sortedBy { it.name }) {
            digest.update(directory.relativize(file).toString().toByteArray())
            digest.update(file.readBytes())
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

private fun sdk(): String =
    listOf("ANDROID_HOME", "ANDROID_SDK_ROOT").firstNotNullOfOrNull { name -> System.getenv(name)?.takeIf { it.isNotEmpty() } }
        ?: (System.getProperty("user.home") + "/Library/Android/sdk")

private fun git(directory: Path, vararg words: String): String =
    succeed(listOf("git", "-C", directory.toString(), "-c", "user.name=entangler", "-c", "user.email=entangler@example.com", *words))

private fun copy(from: Path, to: Path) {
    if (from.isDirectory()) {
        to.createDirectories()
        from.listDirectoryEntries().filterNot { it.name in UNCOPIED }.forEach { copy(it, to.resolve(it.name)) }
    } else {
        Files.copy(from, to, StandardCopyOption.COPY_ATTRIBUTES)
    }
}

private fun delete(directory: Path) {
    if (directory.exists()) {
        Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
    }
}

private fun refusal(message: String): PrintMessage =
    PrintMessage(message, statusCode = 1, printError = true)

private val BUILT = listOf(":app:compileDebugKotlin", ":app:lintDebug")
private val UNCOPIED = setOf("build", ".gradle", ".kotlin", "local.properties")
private const val BUILD_OUTPUT_KEPT = 2000
private const val CHANGES_SHOWN = 400
