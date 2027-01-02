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

package com.toasttab.entangler

import com.toasttab.entangler.analyzer.lint.lint
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.SyncEntry
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText
import com.github.benmanes.caffeine.cache.Scheduler as CacheScheduler

internal const val GRADLE_STAND_IN =
    """#!/bin/sh
for argument in "${'$'}@"; do
    case "${'$'}argument" in
        -Dentangler.out=*) out=${'$'}{argument#-Dentangler.out=} ;;
    esac
done
here=${'$'}(dirname "${'$'}0")
echo run >> "${'$'}here/runs"
cp -R "${'$'}here"/reported/. "${'$'}out"/
"""

// Stop polling if the parent JVM exits. Killing the test run can leave the script running.
internal fun waitingStandIn(go: Path): String =
    GRADLE_STAND_IN.replace("echo run", "while [ ! -e \"$go\" ] && kill -0 \$PPID 2>/dev/null; do sleep 0.05; done; echo run")

internal const val FAILING_GRADLE =
    """#!/bin/sh
echo run >> "${'$'}(dirname "${'$'}0")/runs"
cat <<SAID

FAILURE: Build failed with an exception.

* What went wrong:
A problem occurred configuring project ':app'.
> Not allowed here

* Try:
> Run with --stacktrace option to get the stack trace.

BUILD FAILED in 1s
SAID
exit 1
"""

internal const val SYNCED_CATALOG =
    """[versions]
detekt = "2.0.0"
spotless-lib = "4.12.0"

[libraries]
detekt-cli = { module = "dev.detekt:detekt-cli", version.ref = "detekt" }
spotless-lib = { module = "com.diffplug.spotless:spotless-lib", version.ref = "spotless-lib" }
"""

internal fun git(root: Path, args: List<String>) {
    gitAt(root, null, args)
}

internal fun gitAt(root: Path, at: Long?, args: List<String>) {
    val settings =
        listOf("-c", "user.name=test", "-c", "user.email=test@example.com", "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null")
    val builder = ProcessBuilder(listOf("git", "-C", root.toString()) + settings + args).redirectErrorStream(true)
    if (at != null) {
        builder.environment()["GIT_COMMITTER_DATE"] = "@$at +0000"
    }
    val process = builder.start()
    val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
    check(process.waitFor() == 0) { "git ${args.joinToString(" ")}: $output" }
}

internal fun gitOutput(root: Path, arguments: List<String>): String? =
    com.toasttab.entangler.workspace.git(root, arguments)

internal fun corrupt(root: Path, content: String) {
    val blob = "blob ${content.length}\u0000$content".toByteArray()
    val id = MessageDigest.getInstance("SHA-1").digest(blob).joinToString("") { "%02x".format(it) }
    val stored = root.resolve(".git/objects/${id.take(2)}/${id.drop(2)}")
    stored.toFile().setWritable(true)
    stored.writeText("unreadable")
}

internal fun standIn(root: Path) {
    root.resolve("gradlew").writeText(GRADLE_STAND_IN)
    root.resolve("gradlew").toFile().setExecutable(true)
}

internal fun commitSynced(root: Path, vararg ignored: String) {
    standIn(root)
    root.resolve(".gitignore").writeText((listOf("reported/", "runs", ".gradle/", "build/") + ignored).joinToString("") { "$it\n" })
    git(root, listOf("init", "--quiet"))
    git(root, listOf("add", "."))
    git(root, listOf("commit", "--quiet", "-m", "first"))
}

internal fun linkedTo(directory: Path, main: Path): Worktree {
    val linked = directory.createDirectories().toRealPath().resolve("checkout")
    git(main, listOf("worktree", "add", "--quiet", "--detach", linked.toString()))
    return Worktree(SPANS, linked, Repo(main, Unwatched))
}

internal class SyncedRepository(
    directory: Path
) {
    val base: Path = directory.createDirectories().toRealPath()
    val main: Path = base.resolve("repo").createDirectories()
    val home = homeAt(base.resolve("tool"))
    val worktree = Worktree(SPANS, main, Repo(main, Unwatched))

    init {
        listOf(home.logs, home.scratch).forEach { it.createDirectories() }
        main.resolve("settings.gradle").writeText("include ':app'\n")
        main.resolve("build.gradle").writeText("// root\n")
        main.resolve("app").createDirectories()
        main.resolve("app/build.gradle").writeText("// app\n")
        main.resolve("gradle").createDirectories()
        main.resolve("gradle/libs.versions.toml").writeText(SYNCED_CATALOG)
        commitSynced(main)
        report(main, "9.5.1")
    }

    fun report(root: Path, agp: String) {
        report(
            root,
            """{"path": ":", "dir": "", "script": "build.gradle", "sections": {"detekt": {"version": "2.0.0", "tasks": []}}}""",
            """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": []}, "sections": {"lint": {"agp": "$agp"}}}""",
            emptyMap()
        )
    }

    fun report(root: Path, rootProject: String, app: String, states: Map<String, String>) {
        val reported = root.resolve("reported").createDirectories()
        reported.resolve("%.json").writeText(rootProject)
        reported.resolve("%app.json").writeText(app)
        val directory = reported.resolve("shared/spotless").createDirectories()
        states.forEach { (id, state) -> directory.resolve("$id.json").writeText(state) }
    }

    fun git(vararg args: String) {
        git(main, args.toList())
    }

    var watching: Watching = Unwatched

    var fresh: Duration = Duration.ZERO

    var quiet: Duration = Duration.ZERO

    var stamped: () -> Instant = Instant::now

    var asked: (Path, List<String>) -> String? = ::gitOutput

    val synced = CopyOnWriteArrayList<SyncEntry>()

    var logged: (SyncEntry) -> Unit = synced::add

    fun wirings(): Wirings =
        wirings(GradleProcess, Instant::now) {}

    fun wirings(runner: SyncRunner, clock: () -> Instant, log: (String) -> Unit): Wirings =
        wirings(runner, clock, CacheScheduler.disabledScheduler(), log)

    fun wirings(runner: SyncRunner, clock: () -> Instant, scheduler: CacheScheduler, log: (String) -> Unit): Wirings =
        Wirings(
            SPANS,
            home,
            Disk(SPANS, fresh, UNUSED, ::monotonic, stamped),
            Toolchain(SPANS, Duration.ZERO),
            Runnable::run,
            watching,
            scheduler,
            runner,
            clock,
            quiet,
            builtIn,
            log,
            logged,
            asked,
        )
            .also { settleAfterEach(it, runner) }

    fun runs(root: Path): Int =
        root.resolve("runs").takeIf { it.exists() }?.readLines()?.size ?: 0

    fun models(): List<Path> =
        home.sync
            .takeIf {
                it.exists()
            }
            ?.let { Files.walk(it).use { paths -> paths.filter { path -> path.toString().endsWith(".json") }.toList() } }
            .orEmpty()

    fun agp(wirings: Wirings, worktree: Worktree = this.worktree): String? =
        wirings.of(worktree).at("app")?.lint?.agp
}
