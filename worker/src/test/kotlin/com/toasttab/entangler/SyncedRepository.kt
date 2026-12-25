package com.toasttab.entangler

import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import kotlin.test.assertEquals

internal const val GRADLE_STAND_IN =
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

internal const val SYNCED_CATALOG =
    """[versions]
ktlint = "1.8.0"

[libraries]
ktlint-engine = { module = "com.pinterest.ktlint:ktlint-rule-engine", version.ref = "ktlint" }
"""

private fun git(root: Path, vararg args: String) {
    val settings =
        listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null")
    val process = ProcessBuilder(listOf("git", "-C", root.toString()) + settings + args).redirectErrorStream(true).start()
    val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
    check(process.waitFor() == 0) { "git ${args.joinToString(" ")}: $output" }
}

internal class SyncedRepository {
    val base: Path = Files.createTempDirectory("wirings").toRealPath()
    val main: Path = base.resolve("repo").createDirectories()
    val home = Home(base.resolve("tool"))
    val worktree = Worktree(main, Repo(main))

    init {
        listOf(home.logs, home.scratch).forEach { it.createDirectories() }
        git(main, "init", "--quiet")
        main.resolve("gradlew").writeText(GRADLE_STAND_IN)
        main.resolve("gradlew").toFile().setExecutable(true)
        main.resolve("settings.gradle").writeText("include ':app'\n")
        main.resolve("build.gradle").writeText("// root\n")
        main.resolve("app").createDirectories()
        main.resolve("app/build.gradle").writeText("// app\n")
        main.resolve("gradle").createDirectories()
        main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG)
        main.resolve(".gitignore").writeText("reported/\nruns\n")
        git(main, "add", ".")
        git(main, "commit", "--quiet", "-m", "first")
        report(main, "9.5.1")
    }

    fun report(root: Path, agp: String) {
        report(
            root,
            """{"path": ":", "dir": "", "script": "build.gradle", "ktlint": {"version": "1.8.0", "rules": [], "targets": [{"path": "", "includes": ["**/*.kts"]}]}}""",
            """{"path": ":app", "dir": "app", "script": "app/build.gradle", "lint": {"agp": "$agp", "models": []}}""",
        )
    }

    fun report(root: Path, rootProject: String, app: String) {
        val reported = root.resolve("reported").createDirectories()
        reported.resolve("%.json").writeText(rootProject)
        reported.resolve("%app.json").writeText(app)
    }

    fun git(vararg args: String) {
        git(main, *args)
    }

    fun wirings(): Wirings =
        Wirings(home, Disk(), Toolchain(home) {}, Runnable::run) {}

    fun runs(root: Path): Int =
        root.resolve("runs").takeIf { it.exists() }?.readLines()?.size ?: 0

    fun models(): List<Path> =
        home.sync.takeIf {
            it.exists()
        }?.let { Files.walk(it).use { paths -> paths.filter { path -> path.toString().endsWith(".json") }.toList() } }.orEmpty()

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
