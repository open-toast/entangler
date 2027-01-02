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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.cli.Commands
import com.toasttab.entangler.cli.Compiled
import com.toasttab.entangler.cli.Format
import com.toasttab.entangler.cli.Status
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.transport.Fronts
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val STARTS =
    "entangler works in every git checkout with a Gradle wrapper at its root. The first time a session changes a file in a " +
        "checkout, its Gradle builds are synced in the background, which takes a minute or two.\n"

class CommandsTest(
    @TempDir temporary: Path
) {
    private val synced = SyncedRepository(temporary.resolve("synced"))
    private val home = synced.home
    private val user: Path = synced.base.resolve("user").createDirectories()
    private val settings = Settings(home, emptyMap())
    private val stats = Stats(Journal(home.logs, "stats"), InstantSource.system()) { _, failure -> throw failure }
    private val events = Journal(home.logs, "events")
    private val worktrees = Worktrees(SPANS, Unwatched, USER_HOME)
    private val wirings = synced.wirings()
    private val cache = ResultCache(100)
    private val scheduler =
        Scheduler(
            analyzers = listOf(Keeping()),
            cache = cache,
            warmUpRuns = 0,
            stats = stats,
            history = SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            holders = Holders(settings.agentLimit),
            now = ::monotonic,
            deadlines = Never,
            runLimit = Duration.ofMinutes(5),
            stalled = {},
            ended = {},
            onError = { _, failure -> throw failure },
        )
    private val sessions = Sessions(Duration.ofHours(12), settings.agentIdle, ::monotonic, InstantSource.system(), Never, scheduler::released)
    private val fronts = Fronts(emptyList(), { Answer() }, { "" }, { _, _ -> "" }, {}) { _, failure -> throw failure }
    private val status =
        Status(
            home,
            settings,
            Updates(null, home.update, home.launcher, InstantSource.system()) { null },
            sessions,
            fronts,
            scheduler,
            cache,
            worktrees,
            wirings,
            Toolchain(SPANS, Duration.ZERO),
            emptyList(),
        ) { 0 }
    private val elsewhere = SyncedEngine(temporary.resolve("elsewhere"), """{"path": ":", "dir": ""}""", """{"path": ":app", "dir": "app"}""")
    private val commands =
        Commands(
            home,
            user,
            settings,
            stats,
            events,
            worktrees,
            wirings,
            status,
            Check(worktrees, wirings, scheduler, InstantSource.system()) {},
            Format(worktrees, wirings, emptyList()),
            Compiled(worktrees, elsewhere.wirings, elsewhere.host, emptyList()),
            listOf(ClaudeCode()),
        )

    private fun run(vararg words: String): String =
        commands.run(words.toList()).text

    @Test
    fun `lists commands when the command is missing or unknown`() {
        val listed = "commands: status report stats check format classpath sync mode route install reinstall uninstall stop\n"

        assertThat(run("dance")).isEqualTo(listed)
        assertThat(run()).isEqualTo(listed)
    }

    @Test
    fun `only stop ends the worker and it replies with stopping and sets exit status 0`() {
        val stopped = commands.run(listOf("stop"))
        val pinged = commands.run(listOf("ping"))

        assertThat(stopped.text).isEqualTo("stopping\n")
        assertThat(stopped.exit).isEqualTo(0)
        assertThat(pinged.exit).isNull()
    }

    @Test
    fun `classpath shows the file's compile classpath or usage if no file is given`() {
        val file = elsewhere.synced.main.resolve("app/src/main/kotlin").createDirectories().resolve("A.kt")

        assertThat(run("classpath", file.toString()))
            .isEqualTo("app/src/main/kotlin/A.kt\n  none app does not run Android lint, whose model is where a classpath comes from\n")
        assertThat(run("classpath")).isEqualTo("usage: classpath <file> [lint]\n")
    }

    @Test
    fun `ping returns the worker's process id`() {
        assertThat(run("ping")).isEqualTo("${ProcessHandle.current().pid()}\n")
    }

    @Test
    fun `route shows the setting and source for eligible builds, saves valid routes and lists choices on error`() {
        val first = run("route")
        val set = run("route", "HALF")
        val unknown = run("route", "sometimes")

        assertThat(first).isEqualTo("off, from the default\n")
        assertThat(set).isEqualTo("half, from the saved setting\n")
        assertThat(run("route")).isEqualTo("half, from the saved setting\n")
        assertThat(unknown).isEqualTo("expected one of off on half\n")
    }

    @Test
    fun `mode shows or sets the mode and lists valid modes for an unknown value`() {
        val first = run("mode")
        val set = run("mode", "OFF")
        val unknown = run("mode", "loud")

        assertThat(first).isEqualTo("on\n")
        assertThat(set).isEqualTo("off\n")
        assertThat(run("mode")).isEqualTo("off\n")
        assertThat(unknown).startsWith("expected one of on ")
    }

    @Test
    fun `sync shows usage for a missing path, flags paths outside checkouts and reports each build's result`() {
        val outside = synced.base.resolve("elsewhere").createDirectories()

        assertThat(run("sync")).isEqualTo("usage: sync <path in the repository>\n")
        assertThat(run("sync", outside.toString())).isEqualTo("$outside: not in a git checkout with a Gradle wrapper\n")
        assertThat(run("sync", synced.main.resolve("app").toString())).startsWith(".: 2 projects in ")
        assertThat(synced.runs(synced.main)).isEqualTo(1)
    }

    @Test
    fun `rejects relative sync paths without resolving them against the worker's working directory`() {
        val relative = Path.of("").toAbsolutePath().relativize(synced.main.resolve("app"))

        assertThat(run("sync", relative.toString()))
            .isEqualTo("$relative: not an absolute path, and the worker does not know the directory it was typed in\n")
        assertThat(synced.runs(synced.main)).isEqualTo(0)
    }

    @Test
    fun `stats reports the requested number of hours and defaults to one day`() {
        stats.record("plan µs|keeping", 40)

        val day = run("stats")
        val hour = run("stats", "1")

        assertThat(day).contains("| plan ms, keeping | 1 |")
        assertThat(hour).contains("| plan ms, keeping | 1 |")
    }

    @Test
    fun `report shows no events when the log is empty`() {
        assertThat(run("report")).isEqualTo("no events recorded yet\n")
    }

    @Test
    fun `check and format return results in path order`() {
        val gone = synced.main.resolve("Gone.kt")
        val outside = synced.base.resolve("Outside.kt").also { it.writeText("class Outside\n") }

        assertThat(run("check", gone.toString(), outside.toString())).isEqualTo(
            "$gone: no such file\n$outside: not in a git checkout with a Gradle wrapper\n" +
                "entangler: check failed: 0 files, 0 findings, 0 files not analyzed, 2 paths not checked. " +
                "Next: name paths that exist in a checkout, then run it again.\n"
        )
        assertThat(run("format", outside.toString(), gone.toString())).isEqualTo(
            "$outside: not in a git checkout with a Gradle wrapper\n$gone: unreadable\n" +
                "entangler: format failed: 0 files, 0 rewritten, 0 with problems left, 0 not formatted, 2 paths not reached\n"
        )
    }

    @Test
    fun `install links the tool, writes requested hooks and flags unknown harnesses or missing settings`() {
        val bare = run("install")
        user.resolve(".claude").createDirectories()

        val written = run("install", "claude", "cursor")

        assertThat(bare).isEqualTo("found no Claude Code settings directory in $user\n$STARTS")
        assertThat(Files.readSymbolicLink(user.resolve(".entangler"))).isEqualTo(home.root)
        assertThat(written).contains("unknown harness cursor\n")
        assertThat(written).endsWith(STARTS)
        assertThat(user.resolve(".claude/settings.json").readText()).contains("/hook/claude")
    }

    @Test
    fun `install writes nothing if something other than an installation link blocks the link path`() {
        user.resolve(".claude").createDirectories()
        home.root.createDirectories()
        val inTheWay = user.resolve(".entangler").also { it.writeText("") }

        val said = run("install")

        assertThat(said).isEqualTo("$inTheWay is in the way: it is not a link to an installation\n")
        assertThat(Files.exists(user.resolve(".claude/settings.json"))).isFalse()
    }

    @Test
    fun `reinstall rewrites existing hooks and uninstall removes them`() {
        val settingsFile = user.resolve(".claude").createDirectories().resolve("settings.json")
        run("install", "claude")
        settingsFile.writeText(settingsFile.readText().replace("${home.port}", "1"))

        val refreshed = run("reinstall")
        val restored = settingsFile.readText()
        val removed = run("uninstall")

        assertThat(refreshed).isNotEmpty()
        assertThat(restored).contains("http://127.0.0.1:${home.port}/hook/claude")
        assertThat(removed).isNotEmpty()
        assertThat(settingsFile.readText()).doesNotContain("/hook/claude")
    }
}
