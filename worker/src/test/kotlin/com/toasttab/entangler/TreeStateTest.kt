package com.toasttab.entangler

import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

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
        val committed = readCommitted(root, listOf("src/Missing.kt", "src/Kept.kt", "src", "src/Old Name.kt", "src/Also Missing.kt"))
        assertEquals(mapOf("src/Kept.kt" to "class Kept\n", "src/Old Name.kt" to "class Renamed\n"), committed)
    }

    @Test
    fun `a directory outside a repository has no tree state`() {
        assertNull(readTreeState(Files.createTempDirectory("not-a-repository")))
    }
}
