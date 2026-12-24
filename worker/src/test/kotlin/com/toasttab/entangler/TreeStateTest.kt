package com.toasttab.entangler

import com.toasttab.entangler.workspace.operationUnderWay
import com.toasttab.entangler.workspace.readBranchChanges
import com.toasttab.entangler.workspace.readCommitsSince
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readHead
import com.toasttab.entangler.workspace.readMainCheckout
import com.toasttab.entangler.workspace.readOriginName
import com.toasttab.entangler.workspace.readTreeState
import com.toasttab.entangler.workspace.repositoryName
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun git(root: Path, vararg args: String) {
    val settings = listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null")
    val process = ProcessBuilder(listOf("git", "-C", root.toString()) + settings + args).redirectErrorStream(true).start()
    val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
    check(process.waitFor() == 0) { "git ${args.joinToString(" ")}: $output" }
}

private fun repository(): Path {
    val root = Files.createTempDirectory("tree-state")
    git(root, "init", "--quiet")
    root.resolve("src").createDirectories()
    root.resolve("src/Kept.kt").writeText("class Kept\n")
    root.resolve("src/Gone.kt").writeText("class Gone\n")
    root.resolve("src/Old Name.kt").writeText("class Renamed\n")
    root.resolve(".gitignore").writeText("build/\n")
    git(root, "add", ".")
    git(root, "commit", "--quiet", "-m", "first")
    return root
}

private fun fingerprint(root: Path): String =
    readTreeState(root)!!.fingerprint

class TreeStateTest {
    @Test
    fun `an unchanged tree keeps its fingerprint and lists no changes`() {
        val root = repository()
        val first = readTreeState(root)!!
        assertEquals(emptyList(), first.present)
        assertEquals(first.fingerprint, fingerprint(root))
    }

    @Test
    fun `lists changed, new and renamed files that still exist`() {
        val root = repository()
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        root.resolve("src/New File.kt").writeText("class New\n")
        root.resolve("src/Gone.kt").deleteExisting()
        git(root, "mv", "src/Old Name.kt", "src/New Name.kt")
        assertEquals(setOf("src/Kept.kt", "src/New File.kt", "src/New Name.kt"), readTreeState(root)!!.present.toSet())
    }

    @Test
    fun `lists files in a new directory except ignored files`() {
        val root = repository()
        root.resolve("new module/src/deep").createDirectories()
        root.resolve("new module/build").createDirectories()
        root.resolve("new module/src/First.kt").writeText("class First\n")
        root.resolve("new module/src/deep/Second.kt").writeText("class Second\n")
        root.resolve("new module/build/Generated.kt").writeText("class Generated\n")
        val before = readTreeState(root)!!
        assertEquals(setOf("new module/src/First.kt", "new module/src/deep/Second.kt"), before.present.toSet())
        root.resolve("new module/src/deep/Second.kt").writeText("class Second { }\n")
        assertNotEquals(before.fingerprint, fingerprint(root))
    }

    @Test
    fun `file content, index and commit changes affect the fingerprint`() {
        val root = repository()
        val seen = mutableListOf<String>()
        seen += fingerprint(root)
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        seen += fingerprint(root)
        root.resolve("src/Kept.kt").writeText("class Kept {   }\n")
        seen += fingerprint(root)
        root.resolve("src/Untracked.kt").writeText("class Untracked\n")
        seen += fingerprint(root)
        root.resolve("src/Untracked.kt").writeText("class Untracked { }\n")
        seen += fingerprint(root)
        git(root, "add", ".")
        seen += fingerprint(root)
        git(root, "commit", "--quiet", "-m", "second")
        seen += fingerprint(root)
        assertEquals(seen.size, seen.toSet().size)
    }

    @Test
    fun `reads several files as they were at the commit`() {
        val root = repository()
        root.resolve("src/Kept.kt").writeText("class Changed\n")
        val committed = readCommitted(root, "HEAD", listOf("src/Missing.kt", "src/Kept.kt", "src", "src/Old Name.kt", "src/Also Missing.kt"))
        assertEquals(mapOf("src/Kept.kt" to "class Kept\n", "src/Old Name.kt" to "class Renamed\n"), committed)
    }

    @Test
    fun `lists commits since a known commit oldest first with their changed files`() {
        val root = repository()
        val start = readHead(root)!!
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "second")
        root.resolve("src/Added.kt").writeText("class Added\n")
        root.resolve("src/Gone.kt").deleteExisting()
        git(root, "add", ".")
        git(root, "commit", "--quiet", "-m", "third")

        val commits = readCommitsSince(root, start)

        assertEquals(listOf(listOf("src/Kept.kt"), listOf("src/Added.kt")), commits.map { it.files })
        assertEquals(readHead(root), commits.last().id)
        assertEquals(readHead(root), readTreeState(root)!!.commit)
        assertEquals(mapOf("src/Kept.kt" to "class Kept\n"), readCommitted(root, "${commits.first().id}^", listOf("src/Kept.kt", "src/Added.kt")))
    }

    @Test
    fun `switching branches does not count as a local commit`() {
        val root = repository()
        val start = readHead(root)!!
        git(root, "checkout", "--quiet", "-b", "other")
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "on other")
        val other = readHead(root)!!
        git(root, "checkout", "--quiet", "-")
        git(root, "merge", "--quiet", "--ff-only", "other")

        assertEquals(emptyList(), readCommitsSince(root, start).flatMap { it.files })
        assertEquals(emptyList(), readCommitsSince(root, other))
    }

    @Test
    fun `detects a conflicted merge until it ends, including in linked worktrees`() {
        val main = repository()
        val root = Files.createTempDirectory("linked").resolve("worktree")
        git(main, "worktree", "add", "--quiet", "-b", "here", root.toString())
        git(main, "checkout", "--quiet", "-b", "other")
        main.resolve("src/Kept.kt").writeText("class Kept { val other = 1 }\n")
        git(main, "commit", "--quiet", "-am", "on other")
        root.resolve("src/Kept.kt").writeText("class Kept { val here = 1 }\n")
        git(root, "commit", "--quiet", "-am", "here")
        assertFalse(operationUnderWay(root))

        assertTrue(runCatching { git(root, "merge", "--quiet", "other") }.isFailure)

        assertTrue(operationUnderWay(root))
        assertFalse(operationUnderWay(main))
        git(root, "merge", "--abort")
        assertFalse(operationUnderWay(root))
    }

    @Test
    fun `finds the main checkout from any repo path, including in a linked worktree`() {
        val main = repository().toRealPath()
        val linked = Files.createTempDirectory("linked").resolve("worktree")
        git(main, "worktree", "add", "--quiet", "-b", "here", linked.toString())

        assertEquals(main, readMainCheckout(main.resolve("src")))
        assertEquals(main, readMainCheckout(linked.resolve("src")))
        assertNull(readMainCheckout(Files.createTempDirectory("outside")))
    }

    @Test
    fun `uses the repository name from origin`() {
        val root = repository()
        assertNull(readOriginName(root))
        git(root, "remote", "add", "origin", "git@example.invalid:org/largeapp.git")

        assertEquals("largeapp", readOriginName(root))
        assertEquals("largeapp", repositoryName("https://example.invalid/org/largeapp/"))
        assertEquals("largeapp", repositoryName("example.invalid:largeapp"))
    }

    @Test
    fun `includes committed and uncommitted changes since branching off the default branch`() {
        val origin = repository()
        val root = Files.createTempDirectory("clone")
        git(root, "clone", "--quiet", origin.toString(), ".")
        git(root, "checkout", "--quiet", "-b", "feature")
        root.resolve("src/Kept.kt").writeText("class Kept { }\n")
        git(root, "commit", "--quiet", "-am", "on feature")
        root.resolve("src/New.kt").writeText("class New\n")

        val changes = readBranchChanges(root, readTreeState(root)!!)!!

        assertEquals(setOf("src/Kept.kt", "src/New.kt"), changes.files.toSet())
        assertEquals(mapOf("src/Kept.kt" to "class Kept\n"), readCommitted(root, changes.base, changes.files))
    }

    @Test
    fun `returns no branch changes when origin has no default branch`() {
        val root = repository()

        assertNull(readBranchChanges(root, readTreeState(root)!!))
    }

    @Test
    fun `a directory outside a repository has no tree state`() {
        assertNull(readTreeState(Files.createTempDirectory("not-a-repository")))
    }
}
