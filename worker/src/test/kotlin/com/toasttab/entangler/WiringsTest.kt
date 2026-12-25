package com.toasttab.entangler

import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val WRAPPER =
    """#!/bin/sh
for argument in "${'$'}@"; do
    case "${'$'}argument" in
        -Dentangler.out=*) out=${'$'}{argument#-Dentangler.out=} ;;
    esac
done
here=${'$'}(dirname "${'$'}0")
echo run >> "${'$'}here/runs"
cp "${'$'}here"/reported/*.json "${'$'}out"/
"""

private const val CATALOG =
    """[versions]
ktlint = "1.8.0"

[libraries]
ktlint-engine = { module = "com.pinterest.ktlint:ktlint-rule-engine", version.ref = "ktlint" }
"""

private fun git(root: Path, vararg args: String) {
    val settings = listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null")
    val process = ProcessBuilder(listOf("git", "-C", root.toString()) + settings + args).redirectErrorStream(true).start()
    val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
    check(process.waitFor() == 0) { "git ${args.joinToString(" ")}: $output" }
}

private class SyncedRepository {
    val base: Path = Files.createTempDirectory("wirings").toRealPath()
    val main: Path = base.resolve("repo").createDirectories()
    val home = Home(base.resolve("tool"))
    val worktree = Worktree(main, Repo(main))

    init {
        listOf(home.logs, home.scratch).forEach { it.createDirectories() }
        git(main, "init", "--quiet")
        main.resolve("gradlew").writeText(WRAPPER)
        main.resolve("gradlew").toFile().setExecutable(true)
        main.resolve("settings.gradle").writeText("include ':app'\n")
        main.resolve("build.gradle").writeText("// root\n")
        main.resolve("app").createDirectories()
        main.resolve("app/build.gradle").writeText("// app\n")
        main.resolve("gradle").createDirectories()
        main.resolve("gradle/libs.versions.toml").writeText(CATALOG)
        main.resolve(".gitignore").writeText("reported/\nruns\n")
        git(main, "add", ".")
        git(main, "commit", "--quiet", "-m", "first")
        report(main, "9.5.1")
    }

    fun report(root: Path, agp: String) {
        val reported = root.resolve("reported").createDirectories()
        reported.resolve("%.json").writeText("""{"path": ":", "dir": "", "script": "build.gradle", "ktlint": {"version": "1.8.0", "rules": [], "targets": [{"path": "", "includes": ["**/*.kts"]}]}}""")
        reported.resolve("%app.json").writeText("""{"path": ":app", "dir": "app", "script": "app/build.gradle", "lint": {"agp": "$agp", "models": []}}""")
    }

    fun wirings(): Wirings =
        Wirings(home, Disk(), Toolchain(home) {}, Runnable::run) {}

    fun runs(root: Path): Int =
        root.resolve("runs").takeIf { it.exists() }?.readLines()?.size ?: 0

    fun models(): List<Path> =
        home.sync.takeIf { it.exists() }?.let { Files.walk(it).use { paths -> paths.filter { path -> path.toString().endsWith(".json") }.toList() } }.orEmpty()

    fun agp(wirings: Wirings, worktree: Worktree = this.worktree): String? =
        wirings.of(worktree).at("app")?.lint?.agp

    fun await(count: Int) {
        val deadline = System.currentTimeMillis() + 20_000
        while (models().size < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        assertEquals(count, models().size)
    }
}

class WiringsTest {
    @Test
    fun `sync saves project reports for the worktree to use`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()

        val result = wirings.sync(synced.worktree)

        assertTrue(result.startsWith(".: 2 projects in "), result)
        assertEquals("9.5.1", synced.agp(synced.wirings()))
        assertEquals(1, synced.models().size)
        assertEquals(1, synced.runs(synced.main))
    }

    @Test
    fun `nothing counts as synced until the first sync finishes`() {
        val synced = SyncedRepository()
        Files.delete(synced.main.resolve("gradlew"))

        assertNull(synced.agp(synced.wirings()))
        assertEquals("${synced.main} has no Gradle wrapper and settings script to sync\n", synced.wirings().sync(synced.worktree))
    }

    @Test
    fun `a checkout with identical build logic reuses the model without syncing`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        val linked = synced.base.resolve("linked")
        git(synced.main, "worktree", "add", "--quiet", "--detach", linked.toString())

        assertEquals("9.5.1", synced.agp(synced.wirings(), Worktree(linked, Repo(synced.main))))
        assertEquals(0, synced.runs(linked))
    }

    @Test
    fun `uses the last model after build logic changes until a relevant file triggers a sync`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("build.gradle").writeText("// root, changed\n")
        synced.report(synced.main, "9.6.0")
        val wirings = synced.wirings()

        assertEquals("9.5.1", synced.agp(wirings))
        assertEquals(listOf(""), wirings.of(synced.worktree).unsynced)
        Thread.sleep(300)
        assertEquals(1, synced.runs(synced.main))

        wirings.need(synced.worktree, "app/src/main/kotlin/A.kt")
        synced.await(2)

        assertEquals("9.6.0", synced.agp(synced.wirings()))
        assertEquals(2, synced.runs(synced.main))
    }

    @Test
    fun `inspecting an unsynced checkout skips sync until a relevant file needs it`() {
        val synced = SyncedRepository()
        val wirings = synced.wirings()

        assertNull(synced.agp(wirings))
        assertEquals(listOf(".: not synced"), wirings.describe(synced.worktree))
        Thread.sleep(300)
        assertEquals(0, synced.runs(synced.main))

        wirings.need(synced.worktree, "app/src/main/kotlin/A.kt")
        synced.await(1)

        assertEquals("9.5.1", synced.agp(synced.wirings()))
        assertEquals(1, synced.runs(synced.main))
    }

    @Test
    fun `selects the synced model matching the worktree's script from two versions`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        synced.report(synced.main, "9.6.0")
        synced.wirings().sync(synced.worktree)

        assertEquals("9.6.0", synced.agp(synced.wirings()))
        synced.main.resolve("app/build.gradle").writeText("// app\n")
        assertEquals("9.5.1", synced.agp(synced.wirings()))
        assertEquals(1, synced.models().size)
    }

    @Test
    fun `tracks catalog changes to a version pinned at sync without syncing again`() {
        val synced = SyncedRepository()
        synced.wirings().sync(synced.worktree)
        synced.main.resolve("gradle/libs.versions.toml").writeText(CATALOG.replace("1.8.0", "1.9.0"))
        val wirings = synced.wirings()

        assertEquals("1.9.0", wirings.of(synced.worktree).version(Tool.KTLINT, "1.8.0"))
        assertTrue(wirings.describe(synced.worktree).single().matches(Regex("""\.: 2 projects, synced \S+""")), wirings.describe(synced.worktree).single())
        assertEquals(1, synced.runs(synced.main))
    }

    @Test
    fun `skips nested builds with their own wrapper`() {
        val synced = SyncedRepository()
        val nested = synced.main.resolve("other").createDirectories()
        nested.resolve("settings.gradle").writeText("")
        nested.resolve("gradlew").writeText(WRAPPER)
        git(synced.main, "add", ".")
        git(synced.main, "commit", "--quiet", "-m", "nested")

        assertEquals(listOf("."), synced.wirings().describe(synced.worktree).map { it.substringBefore(':') })
    }
}
