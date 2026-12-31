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
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.int
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.cli.Report
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.harness.antigravity.Antigravity
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.harness.codex.Codex
import com.toasttab.entangler.log.CheckTimings
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.RETRIES
import com.toasttab.entangler.session.SETTLE
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.session.Timer
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.readSurvey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val SOURCE = "app/src/A.kt"
private const val BEFORE = "class A {\n    val old = name!!\n}\n"
private const val AFTER = "class A {\n    val old = name!!\n    val new = other!!\n}\n"
private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle", "tasks": {"detekt": ["detekt"]}}"""
private const val APP_PROJECT = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "tasks": {"detekt": ["detekt"]}}"""
private const val BASELINED_PROJECT =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "tasks": {"detekt": ["detekt"]}, "sections": {"detekt": {"version": "2.0.0", "plugins": [],
        "tasks": [{"name": "detekt", "typed": false, "checked": true, "configs": [], "baseline": "config/baseline.xml"}]}}}"""
private const val EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$SOURCE","old_string":"a","new_string":"b"}"""
private const val LONGER = "class A {\n    val old = name!!\n    val new = other!!\n    val more = third!!\n}\n"
private const val PROPOSAL =
    ""","tool_name":"Edit","tool_input":{"file_path":"$SOURCE","old_string":"    val new = other!!\n","new_string":"    val new = other!!\n    val more = third!!\n"}"""
private const val OTHER = "app/src/B.kt"
private const val MARKED = "class B {\n    val b = name!!\n}\n"
private const val CLEAN = "class C\n"
private const val CALLER = "class B {\n    fun use() {\n        ignored()\n    }\n}\n"
private const val CALLER_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$OTHER","old_string":"a","new_string":"b"}"""
private const val BROKEN = "class A {\n    val old = name!!\n    broken\n}\n"
private const val SHELL = ""","tool_name":"Bash","tool_input":{"command":"python3 rewrite.py"}"""
private const val SEARCH = ""","tool_name":"Grep","tool_input":{"pattern":"name"}"""
private const val LATER = "app/src/Later.kt"
private const val GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew detekt"}"""
private const val SPACED = "app/src/Two Words.kt"
private val TWENTY = "class A {\n" + "    val a = name!!\n".repeat(20) + "}\n"
private val CLAUDE = ClaudeCode()
private val CODEX = Codex()
private val AGY = Antigravity()
private const val AGY_SHELL = ""","toolCall":{"name":"run_command","args":{"CommandLine":"python3 rewrite.py"}}"""
private val SYNC_LIMIT = Duration.ofMinutes(2)
private val IDLE = Duration.ofMinutes(20)
private const val IGNORING = "class A {\n    fun use() {\n        ignored()\n    }\n}\n"
private const val UNCOMPILED = "class A {\n    broken\n}\n"
private const val LISTING = "class A {\n    fun use() {\n        listing()\n    }\n}\n"
private const val ELSEWHERE = "lib/src/C.kt"
private const val ELSEWHERE_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$ELSEWHERE","old_string":"a","new_string":"b"}"""
private const val LACKING = "class A {\n    val fixture = Fixture()\n}\n"
private val FIXTURES = Unbuilt("lib", "debug test fixtures", emptyList(), ":lib:compileDebugTestFixturesKotlin", "")
private const val MISTYPED = "class A {\n    fun use() {\n        mistyped()\n    }\n}\n"
private const val TYPED_PROJECT =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": []}, "sections": {"lint": {"agp": "9.5.1"}}, "tasks": {"detektMain": ["detekt-tr"]}}"""
private const val TYPED_GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew detektMain"}"""
private const val LINTED = """"compile": {"models": []}, "sections": {"lint": {"agp": "9.5.1"}}, "tasks": {"lint": ["lint"], """
private const val LINT_GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew lint"}"""
private const val LAYOUT = "app/src/main/res/layout/screen.xml"
private const val OLD_LAYOUT = "app/src/main/res/layout/old.xml"
private const val IMAGE = "app/src/main/res/drawable-hdpi/icon.png"
private const val MARKED_LAYOUT = "<merge>\n    <!-- name!! -->\n</merge>\n"
private const val CLEAN_LAYOUT = "<merge/>\n"
private const val WIDE_LAYOUT = "app/src/main/res/layout-land/old.xml"

private fun lines(said: String): List<Int> =
    said.lines().filter { "detekt Marked" in it }.map { it.trim().substringBefore(':').toInt() }
private const val BY_A = ""","agent_id":"a""""
private const val BY_B = ""","agent_id":"b""""
private const val ENDING_AGAIN = ""","stop_hook_active":true"""
private const val SPACED_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$SPACED","old_string":"a","new_string":"b"}"""

private class Marked(
    private val wirings: Wirings
) : Analyzer {
    override val id = "detekt"

    @Volatile
    var able = true

    @Volatile
    var strict = true

    @Volatile
    var rebuilding = false

    @Volatile
    var watch: Path? = null

    @Volatile
    var failing = false

    val released = CopyOnWriteArrayList<String>()

    val plans = CopyOnWriteArrayList<Pair<Path, Thread>>()

    @Volatile
    var gate: CountDownLatch? = null

    val waiting = Semaphore(0)

    @Volatile
    var planning: CountDownLatch? = null

    val shared = Fresh<String, Int>(Duration.ZERO)
    val reads = AtomicInteger()

    override fun release(environments: Collection<String>): Int {
        released += environments
        return environments.size
    }

    override fun plan(target: Target): Plan {
        plans += target.checkout.root.resolve(target.relPath) to Thread.currentThread()
        planning?.await()
        shared.get("rules") { reads.incrementAndGet() }
        return if (wirings.of(target.checkout as Worktree).models.isEmpty()) {
            Plan.NotApplicable
        } else if (!able) {
            Plan.Skip("classpath", "nothing is built yet")
        } else {
            val strict = strict
            Plan.Run("marked $strict", Plan.Session("marked", "marked", listOf("marked"))) {
                gate?.let {
                    waiting.release()
                    it.await()
                }
                if (rebuilding) {
                    return@Run Verdict(Outcome.FAILED, emptyList(), "a build was rewriting the classes", unsettled = true, watch = watch)
                }
                if (failing) {
                    return@Run Verdict(Outcome.FAILED, emptyList(), "the tool could not run")
                }
                Verdict(
                    if ("broken" in target.content) Outcome.DEGRADED else Outcome.OK,
                    target.content.lines().mapIndexedNotNull { index, line ->
                        when {
                            "!!" in line && strict -> Finding("detekt", "Marked", "asserts a value is not null", index + 1, 1)
                            line.endsWith(" ") -> Finding("detekt", UNFORMATTED, "ends in a space", index + 1, 1)
                            else -> null
                        }
                    }
                )
            }
        }
    }
}

private class Defaults : Analyzer {
    override val id = "lint"

    override fun plan(target: Target): Plan {
        if ("listing()" in target.content) {
            val module = target.relPath.substringBefore('/')
            return Plan.Run("listing $module", null) {
                Verdict(
                    Outcome.OK,
                    emptyList(),
                    "could not check two",
                    unchecked = Unchecked(module, listOf("ListsFiles", "WalksFiles"), ":$module:lintDebug")
                )
            }
        }
        if ("/res/layout-" !in target.relPath) {
            return Plan.NotApplicable
        }
        val usual = target.checkout.root.resolve(target.relPath).let { it.parent.resolveSibling("layout").resolve(it.fileName) }
        return Plan.Run("defaults ${usual.exists()}", null) {
            Verdict(Outcome.OK, listOfNotNull(Finding("lint", "MissingDefaultResource", "has no default", 1, 1).takeIf { !usual.exists() }))
        }
    }
}

private class Typed(
    private val wirings: Wirings
) : Analyzer {
    override val id = "detekt-tr"

    @Volatile
    var on = false

    @Volatile
    var beside: Path? = null

    override fun plan(target: Target): Plan =
        if (!on || wirings.of(target.checkout as Worktree).models.isEmpty()) {
            Plan.NotApplicable
        } else {
            val lenient = beside?.let { runCatching { it.readText() }.getOrNull() }.orEmpty().contains("lenient")
            Plan.Run("typed $lenient", null) {
                val errors =
                    target.content.lines().mapIndexedNotNull { index, line ->
                        if ("mistyped()" in line) Finding("kotlin", "NO_VALUE_FOR_PARAMETER", "No value passed", index + 1, 1) else null
                    }
                if ("Fixture()" in target.content) {
                    Verdict(Outcome.DEGRADED, emptyList(), "not built here", unbuilt = listOf(FIXTURES))
                } else if (errors.isNotEmpty()) {
                    Verdict(Outcome.DEGRADED, emptyList(), "${errors.size} compiler errors", errors = errors)
                } else {
                    Verdict(
                        Outcome.OK,
                        target.content.lines().mapIndexedNotNull { index, line ->
                            if ("ignored()" in line && !lenient) {
                                Finding("detekt-tr", "Ignored", "ignores what the call returns", index + 1, 1)
                            } else {
                                null
                            }
                        }
                    )
                }
            }
        }
}

private class Paused : Watching {
    @Volatile
    var covering: (Collection<Path>) -> Unit = {}

    private val told = ConcurrentHashMap<Path, (Path?) -> Unit>()

    override fun watch(skip: (Path) -> Boolean, changed: (Path?) -> Unit): Watch =
        object : Watch {
            override fun cover(directories: Collection<Path>, trees: Collection<Path>): Boolean {
                directories.forEach { told[it] = changed }
                covering(directories)
                return false
            }

            override fun close() =
                Unit
        }

    fun changed(root: Path) {
        told.getValue(root)(null)
    }
}

private class Ticks : Timer {
    private val tasks = CopyOnWriteArrayList<Runnable>()

    override fun schedule(executor: Executor, task: Runnable, delay: Duration) {
        check(delay == SETTLE)
        tasks += task
    }

    val waiting: Int
        get() = tasks.size

    fun pass() {
        tasks.removeAt(0).run()
    }
}

class GuidanceTest {
    private val logic = Paused()
    private val synced = SyncedRepository().also { it.watching = logic }
    private val home = synced.home
    private val go = synced.base.resolve("go")

    @Volatile
    private var lasting = Duration.ZERO

    @Volatile
    private var moved = Duration.ZERO
    private val gradle =
        SyncRunner { command, directory, output, limit, stop ->
            GradleProcess.run(command, directory, output, limit, stop).also { moved += lasting }
        }
    private val wirings = synced.wirings(gradle, { Instant.now() + moved }) {}
    private val settings = Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "120000"))
    private val stats = Stats(Journal(home.logs, "stats"), InstantSource.system()) { _, _ -> }
    private val marked = Marked(wirings)
    private val typed = Typed(wirings)
    private val scheduler =
        Scheduler(
            analyzers = listOf(marked, typed, Defaults()),
            cache = ResultCache(100),
            warmUpRuns = 0,
            stats = stats,
            history = SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            holders = Holders(8),
            now = ::monotonic,
            deadlines = Never,
            runLimit = Duration.ofMinutes(5),
            stalled = {},
            ended = {},
            onError = { _, _ -> },
        )
    private val events = Journal(home.logs, "events")

    private var ahead = Duration.ZERO

    private var time: Instant? = null
    private val clock = InstantSource { time ?: Instant.now() }
    private val written = FileClock(Files.createTempDirectory("stamps").resolve("stamp"))
    private val stamps = InstantSource { time ?: written.instant() }

    @Volatile
    private var reading: (Path) -> Unit = {}
    private val read = { root: Path, since: String?, entered: FileTime, seen: Map<String, FileTime> ->
        reading(root)
        readSurvey(root, since, entered, seen)
    }
    private val ticks = Ticks()
    private val sessions = Sessions(Duration.ofHours(1), IDLE, { monotonic() + ahead }, clock, Never, scheduler::released)
    private val guidance =
        Guidance(
            Worktrees(Unwatched),
            wirings,
            scheduler,
            builtIn,
            sessions,
            events,
            settings,
            stats,
            home.launcher,
            Duration.ofHours(1),
            clock,
            stamps,
            read,
            ticks,
        )

    init {
        synced.main.resolve("gradlew").writeText(GRADLE_STAND_IN.replace("echo run", "while [ ! -e \"$go\" ]; do sleep 0.05; done; echo run"))
        synced.main.resolve(SOURCE).parent.createDirectories()
        synced.main.resolve(SOURCE).writeText(BEFORE)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "source")
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT, emptyMap())
    }

    @AfterEach
    fun release() {
        go.writeText("")
    }

    private fun branchFromHere() {
        synced.git("update-ref", "refs/remotes/origin/main", "HEAD")
        synced.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    }

    private fun hook(
        name: String,
        more: String = "",
        harness: Harness = CLAUDE,
        session: String = "s",
        guidance: Guidance = this.guidance
    ): String {
        val event = harness.event(HookPayload.read("""{"hook_event_name":"$name","session_id":"$session","cwd":"${synced.main}"$more}""")!!)!!
        return harness.reply(event, guidance.handle(event))
    }

    private fun changeBuild() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        go.deleteExisting()
        synced.main.resolve("app/build.gradle").writeText("// app, with another dependency\n")
        synced.main.resolve(SOURCE).writeText(IGNORING)
    }

    private fun letSync() {
        go.writeText("")
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        assertThat(wirings.of(synced.worktree).models).isNotEmpty()
    }

    private fun sync() {
        go.writeText("")
        wirings.sync(synced.worktree)
    }

    private fun settle() {
        guidance.settle()
        scheduler.settle()
    }

    private fun looked() {
        guidance.settle("s")
        settle()
    }

    private fun glance() {
        hook("PostToolUse", SHELL)
        looked()
    }

    private fun brief(): Guidance =
        Guidance(
            Worktrees(Unwatched),
            wirings,
            scheduler,
            builtIn,
            sessions,
            events,
            Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "1000")),
            stats,
            home.launcher,
            Duration.ofHours(1),
            clock,
            stamps,
            read,
            ticks,
        )

    private fun visited(): Path {
        val there = linkedTo(synced.main).root
        hook("PostToolUse", shell("git -C $there status"))
        looked()
        hook("PostToolUse", SEARCH)
        return there
    }

    private fun unread(vararg checkouts: Path): String {
        val (them, there) = if (checkouts.size == 1) "1 checkout" to "it" else "${checkouts.size} checkouts" to "them"
        return "entangler: $them could not be read within 1 s, so it is not known yet which source files this session's shell " +
            "commands changed in $there, nor what the analyzers find in its changes there. That is read once git answers, and what " +
            "is found reaches you with a later tool call. If you changed source files there, run this before you finish: " +
            "${home.launcher} check ${checkouts.joinToString(" ")}\n"
    }

    private fun holding(reply: String): String? =
        parseObject(reply)!!.let { it.str("reason") ?: it.obj("hookSpecificOutput")?.str("additionalContext") }

    private fun held(session: String = "s", harness: Harness = CLAUDE): String {
        assertThat(holding(hook("Stop", harness = harness, session = session))).isNotNull()
        return guidance.left(session).groupBy { it.relPath }.entries.joinToString("") { (path, told) ->
            "$path\n" + told.joinToString("") { it.finding.run { "  $line:$column $analyzer $rule: $message\n" } }
        }
    }

    private fun naming(file: String): String =
        "entangler: 1 file has static-analysis findings from this session. Run ${home.launcher} check $file and fix what it prints."

    private fun shell(command: String): String =
        ""","tool_name":"Bash","tool_input":{"command":"${command.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")}"}"""

    private fun said(reply: String): String =
        parseObject(reply)!!.obj("hookSpecificOutput")!!.str("additionalContext")!!

    @Test
    fun `defers type resolution findings during a build script sync and tells the agent once`() {
        changeBuild()

        val edited = said(hook("PostToolUse", EDIT))
        settle()
        val later = hook("PostToolUse", SEARCH)
        letSync()
        val first = hook("PostToolUse", SEARCH)
        settle()
        val synced = first + hook("PostToolUse", SEARCH)

        assertThat(edited).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(edited).contains("it cannot be said whether $SOURCE compiles for every variant the build has. That took ")
        assertThat(edited).endsWith("This waits for it and then prints it: ${home.launcher} check $SOURCE\n")
        assertThat(edited).doesNotContain("Ignored")
        assertThat(later).isEqualTo(NOTHING)
        assertThat(synced).contains("$SOURCE\\n  3:1 detekt-tr Ignored")
        assertThat(synced).doesNotContain("a build file changed")
    }

    @Test
    fun `blocks the turn once while the build script sync is running`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                ticks,
            )
        hook("PostToolUse", EDIT)
        settle()
        glance()

        val held = holding(hook("Stop", guidance = hurried))
        val again = hook("Stop", ENDING_AGAIN, guidance = hurried)

        assertThat(held).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(held).endsWith(
            "Before you finish, run this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
        assertThat(guidance.left("s")).isEmpty()
        assertThat(again).isEqualTo(NOTHING)
    }

    @Test
    fun `a later turn ending during the same sync skips the wait`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                ticks,
            )
        hook("PostToolUse", EDIT)
        settle()
        glance()
        hook("Stop", guidance = hurried)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `a later turn that edits the same file again skips waiting for the same running sync`() {
        changeBuild()
        val hurried =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                ticks,
            )
        hook("PostToolUse", EDIT)
        settle()
        glance()
        hook("Stop", guidance = hurried)
        synced.main.resolve(SOURCE).writeText(IGNORING + "class Later\n")
        hook("PostToolUse", EDIT, guidance = hurried)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `blocks the turn on new findings if the sync finishes as the turn ends`() {
        changeBuild()
        hook("PostToolUse", EDIT)
        go.writeText("")

        val stopped = holding(hook("Stop"))

        assertThat(stopped).isEqualTo(naming(SOURCE))
        assertThat(guidance.left("s").map { "${it.relPath} ${it.finding.line} ${it.finding.rule}" }).containsExactly("$SOURCE 3 Ignored")
    }

    @Test
    fun `checks pre-sync edits against the original content once the checkout syncs`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(NOTHING)
        assertThat(go.exists()).isFalse()
        letSync()
        val stopped = hook("Stop")
        val left = guidance.left("s")

        assertThat(stopped).isEqualTo("""{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"${naming(SOURCE)}"}}""")
        assertThat(left.map { "${it.relPath} ${it.finding.line} ${it.finding.rule}" }).containsExactly("$SOURCE 3 Marked")
    }

    @Test
    fun `idle sessions release compiler sessions and only get new findings when they resume`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")
        ahead += IDLE + Duration.ofMinutes(1)

        val rested = sessions.rest()
        val returned = hook("UserPromptSubmit")
        settle()
        val again = hook("UserPromptSubmit")
        synced.main.resolve(SOURCE).writeText(LONGER)
        val changed = hook("PostToolUse", EDIT)
        settle()
        val later = changed + hook("UserPromptSubmit")
        hook("Stop")

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(rested).isEqualTo(1)
        assertThat(marked.released).containsExactly("marked")
        assertThat(returned + again).doesNotContain("detekt Marked")
        assertThat(later).contains("4:1 detekt Marked")
        assertThat(later).doesNotContain("3:1 detekt Marked")
        assertThat(guidance.left("s").map { it.finding.line }).containsExactly(3, 4).inOrder()
    }

    @Test
    fun `on resume skips files whose committed contents git can no longer read`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()
        corrupt(synced.main, BEFORE)

        val returned = hook("UserPromptSubmit")
        settle()
        val stopped = hook("Stop")

        assertThat(returned + stopped).doesNotContain("detekt Marked")
        assertThat(stopped).isEqualTo(NOTHING)
    }

    @Test
    fun `on resume skips files that have disappeared`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()
        synced.main.resolve(SOURCE).deleteExisting()

        val returned = hook("UserPromptSubmit")
        settle()
        val stopped = hook("Stop")

        assertThat(returned + stopped).doesNotContain("detekt Marked")
        assertThat(stopped).isEqualTo(NOTHING)
    }

    @Test
    fun `uses the same one-line message as the reason for blocking the turn`() {
        sync()
        hook("SessionStart", harness = CODEX)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL, CODEX)

        val stopped = parseObject(hook("Stop", harness = CODEX))!!

        assertThat(stopped.str("decision")).isEqualTo("block")
        assertThat(stopped.str("reason")).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `ignores proposed edits that were never applied`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)

        val proposed = hook("PreToolUse", PROPOSAL)
        settle()
        val told = edited + proposed + hook("UserPromptSubmit")

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(told).doesNotContain("4:1 detekt Marked")
    }

    @Test
    fun `omits existing findings even if the analyzer couldn't check the file at first`() {
        sync()
        marked.able = false
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        marked.able = true
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", EDIT)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).contains("4:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `reports compiler errors confirmed by type resolution if the file previously compiled`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(MISTYPED)
        hook("PostToolUse", EDIT)

        assertThat(held()).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER: No value passed")
    }

    @Test
    fun `counts a resolved compiler error as fixed and reports it again if it returns`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(MISTYPED)
        hook("PostToolUse", EDIT)
        assertThat(held()).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        assertThat(hook("Stop")).isEqualTo(NOTHING)

        synced.main.resolve(SOURCE).writeText(MISTYPED)

        assertThat(said(hook("PostToolUse", EDIT))).contains("3:1 kotlin NO_VALUE_FOR_PARAMETER")
        assertThat(Report.render(events.file)).contains("turn ends 2, blocked 1, findings fixed before the turn ended 1, still present 1")
    }

    @Test
    fun `reports compiler errors that would fail a Gradle task that resolves types`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(MISTYPED)

        val advised = said(hook("PreToolUse", TYPED_GRADLE))

        assertThat(advised).contains("the analyzers behind detektMain report these problems")
        assertThat(advised).contains("$SOURCE\n  3:1 kotlin NO_VALUE_FOR_PARAMETER")
    }

    @Test
    fun `suppresses compiler errors if the file already failed to compile`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText("class A {\n    fun use() {\n        mistyped()\n    }\n}\n")
        synced.git("commit", "--quiet", "-am", "does not compile")

        synced.main.resolve(SOURCE).writeText("class A {\n    fun use() {\n        mistyped()\n        mistyped()\n    }\n}\n")
        hook("PostToolUse", EDIT)

        val reason = holding(hook("Stop"))

        assertThat(reason).doesNotContain("NO_VALUE_FOR_PARAMETER")
        assertThat(reason).contains("could not be completed")
    }

    @Test
    fun `withholds and counts findings when analysis of the previous file contents is unreliable`() {
        sync()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        synced.git("commit", "--quiet", "-am", "broken")

        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(Report.render(events.file)).contains("findings told to the agent: 0, withheld as unreliable: 2")
    }

    @Test
    fun `checks changed files in batches and picks up the rest on the next pass`() {
        sync()
        hook("SessionStart")
        repeat(45) { synced.main.resolve("app/src/Many$it.kt").writeText(MARKED) }

        hook("PostToolUse", SHELL)
        looked()
        hook("Stop")
        settle()
        val stopped = holding(hook("Stop"))

        assertThat(guidance.left("s")).hasSize(45)
        assertThat(stopped).startsWith("entangler: 45 files have static-analysis findings from this session (app/src/Many")
        assertThat(stopped).endsWith(" and 40 more). Run ${home.launcher} check . and fix what it prints.")
    }

    @Test
    fun `processes files committed by a shell command in batches`() {
        sync()
        hook("SessionStart")
        repeat(45) { synced.main.resolve("app/src/Many$it.kt").writeText(MARKED) }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "many")

        hook("PostToolUse", SHELL)
        looked()
        hook("Stop")
        settle()
        val stopped = holding(hook("Stop"))

        assertThat(guidance.left("s")).hasSize(45)
        assertThat(stopped).startsWith("entangler: 45 files have static-analysis findings from this session (app/src/Many")
        assertThat(stopped).endsWith(" and 40 more). Run ${home.launcher} check . and fix what it prints.")
    }

    @Test
    fun `matches shell changes to edits made through a checkout symlink`() {
        sync()
        val linked = Files.createSymbolicLink(synced.base.resolve("link"), synced.main).resolve(SOURCE)
        val edit = ""","tool_name":"Edit","tool_input":{"file_path":"$linked","old_string":"a","new_string":"b"}"""
        hook("PreToolUse", edit)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", edit)
        synced.main.resolve(SOURCE).writeText(LONGER)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(lines(reason)).containsExactly(3, 4)
    }

    @Test
    fun `withholds findings when git can't read the previous file content`() {
        sync()
        corrupt(synced.main, BEFORE)
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", EDIT)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `uses the committed version when a file was too large to read before the edit`() {
        sync()
        synced.main.resolve(SOURCE).writeText(BEFORE + "// filler\n".repeat(120_000))
        synced.git("commit", "--quiet", "-am", "large")

        hook("PreToolUse", EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `ignores changes already present when the session entered the checkout`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("SessionStart")

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a session claims a file that already differed at checkout only after a later edit`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        time = Files.getLastModifiedTime(synced.main.resolve(OTHER)).toInstant() - Duration.ofMinutes(1)
        hook("SessionStart")

        hook("PostToolUse", SHELL)

        assertThat(held()).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `logs the time each event arrived`() {
        val arrived = Instant.parse("2026-01-01T00:00:00Z")
        time = arrived

        hook("SessionStart")

        assertThat(events.file.readLines().single()).contains("\"at\":${arrived.toEpochMilli()},")
    }

    @Test
    fun `reports a shell edit once as part of the session`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", SHELL)
        val reason = held()
        settle()

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `tracks layouts written by the session's shell but ignores images`() {
        sync()
        hook("SessionStart")
        listOf(LAYOUT, IMAGE).forEach { synced.main.resolve(it).parent.createDirectories() }
        synced.main.resolve(LAYOUT).writeText(MARKED_LAYOUT)
        synced.main.resolve(IMAGE).writeText(MARKED_LAYOUT)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(reason).contains("$LAYOUT\n  2:1 detekt Marked")
        assertThat(reason).doesNotContain(IMAGE)
    }

    @Test
    fun `skips feedback when a shell command restores the original file`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(BEFORE)

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `stops planning a file once it detects that a shell command reverted it`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        val told = hook("UserPromptSubmit")
        val planned = marked.plans.size
        synced.main.resolve(SOURCE).writeText(BEFORE)

        hook("PostToolUse", SHELL)
        looked()

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(marked.plans.drop(planned).map { it.first }).doesNotContain(synced.main.resolve(SOURCE))
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `the next shell command waits for the previous edit to be checked and gets its findings`() {
        val patient =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "120000")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                ticks,
            )
        sync()
        hook("SessionStart", guidance = patient)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, guidance = patient)

        val told = hook("PreToolUse", SHELL, guidance = patient)

        assertThat(said(told)).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    @Timeout(60)
    fun `skips findings for files deleted before reporting`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val edited = hook("PostToolUse", EDIT)
        marked.waiting.acquire()
        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()
        settle()

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `skips reporting results if the file changed after analysis`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(BEFORE)

        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
    }

    @Test
    fun `hides existing findings after a shell command changes a file`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `ignores files another session edited while a shell command ran`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT, session = "other")

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("3:1 detekt Marked")
    }

    @Test
    fun `a later shell command in the same checkout does not report another session's shell edit`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL, session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, session = "other")
        guidance.settle("other")

        hook("PreToolUse", SHELL)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `only the session whose shell command edited the file gets the report in a shared checkout`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", SHELL)
        val reason = held()
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("Stop", session = "other")).isEqualTo(NOTHING)
    }

    @Test
    fun `the first session to find an edit owns it if no shell command was running`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PreToolUse", SHELL)
        hook("PostToolUse", SHELL)
        val reason = held()
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("Stop", session = "other")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports Gradle configuration errors once after the session changes the build`() {
        sync()
        hook("SessionStart")
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", EDIT)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val told = hook("PostToolUse", SEARCH)

        assertThat(told).contains("Gradle cannot configure this build as the checkout is now")
        assertThat(told).contains("> Not allowed here")
        assertThat(hook("PostToolUse", SEARCH)).doesNotContain("Gradle cannot configure")
    }

    @Test
    fun `saves Gradle configuration errors for the next reply when the turn cannot end`() {
        sync()
        hook("SessionStart")
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        settle()

        val held = holding(hook("Stop"))
        val told = hook("PostToolUse", SEARCH)

        assertThat(held).contains(naming(SOURCE))
        assertThat(told).contains("Gradle cannot configure this build as the checkout is now")
    }

    @Test
    fun `the next editor inherits findings for a file changed by a shell command`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()

        hook("PostToolUse", EDIT, session = "other")

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("3:1 detekt Marked")
    }

    @Test
    fun `hides existing typed findings while the file is the session's only change`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")

        synced.main.resolve(OTHER).writeText("$CALLER\n")
        hook("PostToolUse", CALLER_EDIT)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports a typed finding in a second changed file even if its previous contents show it too`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")
        synced.main.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", EDIT)

        synced.main.resolve(OTHER).writeText("$CALLER\n")
        hook("PostToolUse", CALLER_EDIT)

        assertThat(held()).contains("$OTHER\n  3:1 detekt-tr Ignored")
    }

    @Test
    fun `reanalyzes a file when the session changes another file its analysis reads`() {
        typed.on = true
        typed.beside = synced.main.resolve(OTHER)
        sync()
        synced.main.resolve(OTHER).writeText("// lenient\n")
        synced.main.resolve(SOURCE).writeText(CALLER)
        hook("PostToolUse", EDIT)
        settle()

        synced.main.resolve(OTHER).writeText(CLEAN)
        val edit = hook("PostToolUse", CALLER_EDIT)
        settle()

        assertThat(edit + hook("UserPromptSubmit")).contains("3:1 detekt-tr Ignored")
    }

    @Test
    fun `defers excess findings to the next reply`() {
        sync()
        synced.main.resolve(SOURCE).writeText(TWENTY)
        val gate = CountDownLatch(1)
        marked.gate = gate
        hook("PostToolUse", EDIT)
        gate.countDown()
        settle()

        val first = said(hook("UserPromptSubmit"))
        val second = said(hook("UserPromptSubmit"))

        assertThat(lines(first)).containsExactlyElementsIn(2..16).inOrder()
        assertThat(first).contains("and 5 more\n")
        assertThat(lines(second)).containsExactlyElementsIn(17..21).inOrder()
        assertThat(second).doesNotContain("more")
    }

    @Test
    fun `blocks on all remaining findings and counts even those omitted for space as reported`() {
        sync()
        synced.main.resolve(SOURCE).writeText(TWENTY)
        hook("PostToolUse", EDIT)
        settle()
        hook("UserPromptSubmit")

        val reason = held()

        assertThat(lines(reason)).containsExactlyElementsIn(2..21).inOrder()
        assertThat(events.file.readLines().sumOf { parseObject(it)!!.list("told").size }).isEqualTo(20)
    }

    @Test
    fun `rechecks an unchanged file at turn end if analyzer rules changed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        marked.strict = false

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `skips recording an analysis already reported if nothing changed before turn end`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("UserPromptSubmit")

        hook("Stop")

        assertThat(parseObject(events.file.readLines().last())!!.list("analyses")).isEmpty()
    }

    @Test
    fun `rechecks the checkout at turn end only if a tool could have changed a file unnoticed`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()
        assertThat(hook("PreToolUse", SHELL)).contains(OTHER)
        synced.main.resolve(LATER).writeText(MARKED)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        val afterAnEdit = held()
        hook("PostToolUse", SEARCH)
        hook("Stop")
        settle()
        val afterASearch = held()

        assertThat(afterAnEdit).contains(OTHER)
        assertThat(afterAnEdit).contains("3:1 detekt Marked")
        assertThat(afterAnEdit).doesNotContain(LATER)
        assertThat(afterASearch).contains(LATER)
    }

    @Test
    fun `defers findings until after a shell command if the agent cannot receive pre-call feedback`() {
        fun agy(event: String, more: String = ""): String {
            val read = AGY.event(HookPayload.read("""{"hookEventName":"$event","conversationId":"s","cwd":"${synced.main}"$more}""")!!)!!
            return AGY.reply(read, guidance.handle(read))
        }
        sync()
        agy("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        agy("PostToolUse", AGY_SHELL)
        looked()

        val before = agy("PreToolUse", AGY_SHELL)
        val after = agy("PostToolUse", """$AGY_SHELL,"result":"done"""")

        assertThat(before).isEqualTo("{}")
        assertThat(parseObject(after)!!.str("overwriteResult")).startsWith("done\n\n")
        assertThat(after).contains(OTHER)
    }

    @Test
    fun `always rechecks at turn end if the harness reports only shell commands and patches`() {
        sync()
        hook("SessionStart", harness = CODEX)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, CODEX)
        looked()
        assertThat(hook("PreToolUse", SHELL, CODEX)).contains(OTHER)
        synced.main.resolve(LATER).writeText(MARKED)
        hook("Stop", harness = CODEX)
        settle()

        assertThat(held(harness = CODEX)).contains(LATER)
    }

    @Test
    fun `retries a failed git check at turn end`() {
        sync()
        hook("SessionStart")
        val merging = synced.main.resolve(".git/MERGE_HEAD").also { it.writeText("") }
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        Files.delete(merging)

        assertThat(held()).contains(OTHER)
    }

    @Test
    fun `blocks the end of the turn once for a file no analyzer could check`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()

        val reason = holding(hook("Stop"))

        assertThat(reason).startsWith("entangler: static analysis could not be completed here for ")
        assertThat(reason).contains(SOURCE)
        assertThat(parseObject(events.file.readLines().last())!!.int("unanalyzed")).isEqualTo(1)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `warns once with the build task for classes no worktree built without blocking turn end`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(LACKING)
        val edited = hook("PostToolUse", EDIT)
        settle()

        val told = edited + hook("UserPromptSubmit")

        assertThat(told).contains(SOURCE)
        assertThat(told).contains(
            " uses classes that no worktree of this repository has built: the debug test fixtures of lib. The analyzers that " +
                "resolve types cannot check it until those are built, and the unresolved references may not be errors in your " +
                "change. This Gradle task builds them: :lib:compileDebugTestFixturesKotlin. The file is checked again here once " +
                "they are built."
        )
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports unchecked lint rules once per module per session without blocking turn end`() {
        sync()
        synced.main.resolve(SOURCE).writeText(LISTING)
        val first = hook("PostToolUse", EDIT)
        settle()
        val told = first + hook("UserPromptSubmit")
        val logged = events.file.readLines().mapNotNull { parseObject(it)!!.list("unchecked").takeIf { rules -> rules.isNotEmpty() } }
        synced.main.resolve(OTHER).writeText(LISTING)
        val second = hook("PostToolUse", CALLER_EDIT)
        settle()
        val again = second + hook("UserPromptSubmit")
        synced.main.resolve(ELSEWHERE).parent.createDirectories()
        synced.main.resolve(ELSEWHERE).writeText(LISTING)
        val third = hook("PostToolUse", ELSEWHERE_EDIT)
        settle()
        val elsewhere = third + hook("UserPromptSubmit")

        assertThat(told).contains(
            "entangler: lint here cannot check ListsFiles, WalksFiles in app, because those checks list the module's files and lint " +
                "here reads one file at a time. Findings from those rules will not come from entangler. Only :app:lintDebug reports them."
        )
        assertThat(told.split("cannot check")).hasSize(2)
        assertThat(logged.map { rules -> rules.map { it.toString() } }).containsExactly(listOf("\"ListsFiles\"", "\"WalksFiles\""))
        assertThat(again).doesNotContain("cannot check")
        assertThat(elsewhere).contains("cannot check ListsFiles, WalksFiles in lib,")
        assertThat(elsewhere).contains("Only :lib:lintDebug reports them.")
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports unchecked rules at the next prompt if turn end reads the lint result first`() {
        sync()
        hook("SessionStart", harness = CODEX)
        synced.main.resolve(SOURCE).writeText(LISTING)
        hook("PostToolUse", SHELL, CODEX)
        looked()

        val stopped = hook("Stop", harness = CODEX)
        val prompted = hook("UserPromptSubmit", harness = CODEX)

        assertThat(stopped).isEqualTo(NOTHING)
        assertThat(prompted).contains("entangler: lint here cannot check ListsFiles, WalksFiles in app,")
        assertThat(hook("UserPromptSubmit", harness = CODEX)).isEqualTo(NOTHING)
    }

    private fun unsettle(content: String) {
        sync()
        marked.rebuilding = true
        synced.main.resolve(SOURCE).writeText(content)
        hook("PostToolUse", EDIT)
        settle()
    }

    private fun quiet() {
        repeat(2) {
            ticks.pass()
            settle()
        }
    }

    private fun logged(): List<String> =
        events.file
            .readLines()
            .flatMap { line -> parseObject(line)!!.list("analyses").map { it.toString() } }
            .filter { "\"analyzer\":\"detekt\"" in it && SOURCE in it }

    @Test
    fun `replans once classes stop changing and stays silent if the file is clean`() {
        unsettle(CLEAN)

        marked.rebuilding = false
        quiet()
        val prompted = hook("UserPromptSubmit")
        val stopped = hook("Stop")

        assertThat(prompted).doesNotContain("rewriting")
        assertThat(prompted).doesNotContain("is not finished")
        assertThat(stopped).isEqualTo(NOTHING)
        assertThat(logged().last()).contains("\"outcome\":\"OK\"")
        assertThat(logged().last()).contains("\"retries\":1")
        assertThat(ticks.waiting).isEqualTo(0)
    }

    @Test
    fun `reports findings in the next reply after retrying a file whose classes were being rebuilt`() {
        unsettle(AFTER)
        val during = hook("UserPromptSubmit")

        marked.rebuilding = false
        quiet()
        val after = said(hook("UserPromptSubmit"))

        assertThat(during).doesNotContain("Marked")
        assertThat(during).doesNotContain("rewriting")
        assertThat(after).contains("3:1 detekt Marked: asserts a value is not null")
    }

    @Test
    fun `retries the same content three times before reporting a rebuild at turn end`() {
        unsettle(AFTER)

        repeat(RETRIES) { quiet() }
        val waiting = ticks.waiting
        val during = hook("UserPromptSubmit")
        val stopped = holding(hook("Stop"))
        val last = hook("Stop")

        assertThat(waiting).isEqualTo(1)
        assertThat(during).doesNotContain("rewriting")
        assertThat(stopped).startsWith("entangler: a build was rewriting the classes ")
        assertThat(stopped).contains("run ${home.launcher} check ")
        assertThat(stopped).doesNotContain("could not be completed")
        assertThat(last).isEqualTo(NOTHING)
        assertThat(marked.plans.count { it.first.endsWith(SOURCE) }).isAtLeast(RETRIES + 1)
    }

    @Test
    fun `after retries stop, reports a previously unfinished file once in the next reply without blocking`() {
        unsettle(AFTER)

        val early = holding(hook("Stop"))
        repeat(RETRIES) { quiet() }
        val later = hook("Stop")
        val told = said(hook("UserPromptSubmit"))
        val again = hook("UserPromptSubmit")

        assertThat(early).startsWith("entangler: static analysis of $SOURCE is not finished")
        assertThat(later).isEqualTo(NOTHING)
        assertThat(told).contains("entangler: a build was rewriting the classes ")
        assertThat(told).contains(SOURCE)
        assertThat(again).doesNotContain("rewriting")
    }

    private fun watching(watch: Path) {
        marked.watch = watch
        unsettle(CLEAN)
        ticks.pass()
        settle()
    }

    private fun plannedAgain(): Boolean {
        val before = marked.plans.size
        ticks.pass()
        settle()
        return marked.plans.size > before
    }

    @Test
    fun `replans only after the changed class directory stays stable for one polling interval`() {
        val classes = synced.base.resolve("out/classes")
        val marker = classes.resolve("META-INF").createDirectories().resolve("app.kotlin_module")
        marker.writeText("module")
        watching(classes)

        classes.resolve("A.class").writeText("first")
        val added = plannedAgain()
        Files.setLastModifiedTime(marker, FileTime.from(Instant.parse("2030-01-01T00:00:00Z")))
        val compiled = plannedAgain()
        classes.resolve("A.class").writeText("second, and longer")
        val rewritten = plannedAgain()
        val still = plannedAgain()

        assertThat(listOf(added, compiled, rewritten)).containsExactly(false, false, false)
        assertThat(still).isTrue()
    }

    @Test
    fun `replans once the missing class directory returns and stabilizes`() {
        val classes = synced.base.resolve("out/classes")
        watching(classes)

        val gone = plannedAgain()
        classes.createDirectories().resolve("A.class").writeText("first")
        val back = plannedAgain()
        val still = plannedAgain()

        assertThat(listOf(gone, back)).containsExactly(false, false)
        assertThat(still).isTrue()
    }

    @Test
    fun `replans once the missing jar returns and stays unchanged for one polling interval`() {
        val jar = synced.base.resolve("out/classes.jar")
        watching(jar)

        val gone = plannedAgain()
        jar.parent.createDirectories()
        jar.writeText("first")
        val back = plannedAgain()
        jar.writeText("second, and longer")
        val written = plannedAgain()
        val still = plannedAgain()

        assertThat(listOf(gone, back, written)).containsExactly(false, false, false)
        assertThat(still).isTrue()
    }

    @Test
    fun `stops retrying if classes are still changing five minutes after the first unsettled run`() {
        time = Instant.parse("2030-01-01T00:00:00Z")
        unsettle(AFTER)
        ticks.pass()
        settle()

        time = Instant.parse("2030-01-01T00:05:00Z")
        val before = marked.plans.size
        ticks.pass()
        settle()
        val waiting = ticks.waiting
        val planned = marked.plans.size
        val stopped = holding(hook("Stop"))

        assertThat(waiting).isEqualTo(0)
        assertThat(planned).isEqualTo(before)
        assertThat(stopped).startsWith("entangler: a build was rewriting the classes ")
    }

    @Test
    fun `cancels the pending retry and analyzes the new content when the file changes`() {
        unsettle(CLEAN)
        ticks.pass()
        settle()

        marked.rebuilding = false
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val planned = marked.plans.size
        ticks.pass()
        settle()

        assertThat(marked.plans.size).isEqualTo(planned)
        assertThat(ticks.waiting).isEqualTo(0)
        assertThat(edited + hook("UserPromptSubmit")).contains("detekt Marked")
        assertThat(logged().none { "retries" in it }).isTrue()
    }

    @Test
    fun `leaves the retry to sync if the build script changes while the file waits`() {
        unsettle(CLEAN)
        ticks.pass()
        settle()

        synced.main.resolve("app/build.gradle").writeText("// changed\n")
        val planned = marked.plans.size
        ticks.pass()
        settle()

        assertThat(marked.plans.size).isEqualTo(planned)
        assertThat(ticks.waiting).isEqualTo(0)
    }

    @Test
    fun `drops pending retries when the session goes idle`() {
        unsettle(CLEAN)
        ticks.pass()
        settle()

        ahead += IDLE + Duration.ofMinutes(1)
        sessions.rest()
        val planned = marked.plans.size
        ticks.pass()
        settle()

        assertThat(marked.plans.size).isEqualTo(planned)
        assertThat(ticks.waiting).isEqualTo(0)
    }

    @Test
    fun `lists a file awaiting retry as unfinished at the first turn end only`() {
        unsettle(CLEAN)
        ticks.pass()
        settle()

        val first = holding(hook("Stop"))
        val second = hook("Stop")
        marked.rebuilding = false
        quiet()
        val third = hook("Stop")

        assertThat(first)
            .isEqualTo(
                "entangler: static analysis of $SOURCE is not finished, so what it finds is not known yet. Before you finish, run " +
                    "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
            )
        assertThat(second).isEqualTo(NOTHING)
        assertThat(third).isEqualTo(NOTHING)
    }

    @Test
    fun `blocks the end of the turn again if the file changes and still cannot be analyzed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop")
        synced.main.resolve(SOURCE).writeText("$UNCOMPILED\n")
        hook("PostToolUse", EDIT)
        settle()

        assertThat(holding(hook("Stop"))).contains("could not be completed")
    }

    @Test
    @Timeout(60)
    fun `findings do not block the end of a turn if the file is deleted during analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")
        synced.main.resolve(SOURCE).writeText("$AFTER\n")
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(ended.join()).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.int("unresolved")).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `an inconclusive result does not block the end of a turn if the file is deleted during analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop") }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(ended.join()).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.int("unanalyzed")).isEqualTo(0)
    }

    @Test
    @Timeout(60)
    fun `deleting a file during analysis lets the subagent stop`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        synced.main.resolve(SOURCE).writeText(BROKEN)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("SubagentStop", BY_A) }
        marked.waiting.acquire()

        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()

        assertThat(ended.join()).isEqualTo(NOTHING)
    }

    @Test
    fun `an inconclusive result lets the turn end during a git rewrite but blocks it after git finishes`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        val lock = synced.main.resolve(".git/index.lock")
        lock.writeText("")

        val during = hook("Stop")
        val recorded = parseObject(events.file.readLines().last())!!.int("unanalyzed")
        lock.deleteExisting()
        val after = holding(hook("Stop"))

        assertThat(during).isEqualTo(NOTHING)
        assertThat(recorded).isEqualTo(1)
        assertThat(after).startsWith("entangler: static analysis could not be completed here for ")
        assertThat(after).contains(SOURCE)
    }

    @Test
    fun `rereads a file skipped at turn end on the first event after git finishes rewriting the checkout`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        val lock = synced.main.resolve(".git/index.lock")
        lock.writeText("")
        hook("Stop")
        settle()
        synced.main.resolve(SOURCE).writeText(AFTER)
        marked.plans.clear()

        hook("UserPromptSubmit")
        settle()
        val during = marked.plans.map { it.first }
        lock.deleteExisting()
        hook("UserPromptSubmit")
        settle()

        assertThat(during).isEmpty()
        assertThat(marked.plans.map { it.first }).contains(synced.main.resolve(SOURCE))
        assertThat(hook("UserPromptSubmit")).contains("3:1 detekt Marked")
    }

    @Test
    fun `an inconclusive result blocks the next turn from ending even if git still holds the lock`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()
        synced.main.resolve(".git/index.lock").writeText("")
        hook("Stop")

        assertThat(holding(hook("Stop"))).contains("could not be completed")
    }

    @Test
    fun `stays silent on the second stop attempt and reports pending findings at the next prompt`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT)

        assertThat(hook("Stop", ENDING_AGAIN)).isEqualTo(NOTHING)
        settle()

        assertThat(edited + hook("UserPromptSubmit")).contains("3:1 detekt Marked")
    }

    @Test
    fun `reports a fixed finding again if it returns`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        hook("Stop")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        assertThat(hook("Stop")).isEqualTo(NOTHING)

        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(said(hook("PostToolUse", EDIT))).contains("3:1 detekt Marked")
    }

    @Test
    fun `reports new branch findings for Gradle tasks covered by the analyzers`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("the analyzers behind detekt report these problems in the source files this branch changes")
        assertThat(advised).contains("$SOURCE\n  3:1 detekt Marked")
        assertThat(advised).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `carries excess Gradle task findings over to the next reply`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(TWENTY)

        val first = said(hook("PreToolUse", GRADLE))
        val second = said(hook("PreToolUse", GRADLE))

        assertThat(lines(first)).containsExactlyElementsIn(2..16).inOrder()
        assertThat(first).contains("and 5 more\n")
        assertThat(lines(second)).containsExactlyElementsIn(17..21).inOrder()
    }

    @Test
    fun `says covered Gradle tasks are unnecessary when the analyzers find nothing`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("detekt in that command repeats analyzers that found no problems in the 1 source file this branch changes")
    }

    @Test
    fun `flags unnecessary Gradle tasks in variables, loops, scripts and background commands`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        val scratch = synced.base.resolve("scratch").createDirectories()
        val gate = "G=\"./gradlew --offline\"\nP=:app\n\$G \$P:detekt --continue\n"
        synced.main.resolve("build").createDirectories().resolve("final.sh").writeText(gate)
        synced.main.resolve("x.sh").writeText("#!/bin/sh\n./gradlew detekt\n")
        scratch.resolve("final.sh").writeText("cd ${synced.main}/app\n../gradlew detekt\n")
        val commands =
            listOf(
                "G=\"./gradlew --offline\"; \$G :app:detekt",
                "P=:app; ./gradlew \$P:detekt",
                "G=./gradlew; P=:app; for t in detekt; do \$G \$P:\$t; done",
                "cat > final.sh <<'EOF'\n${gate}EOF\nbash final.sh",
                "./gradlew :app:detekt --continue > gate.log 2>&1 &",
                "bash build/final.sh",
                "sh ./x.sh 2>&1 | tail -40",
                "./x.sh",
                "bash $scratch/final.sh > $scratch/gate.log 2>&1",
            )

        val advised = commands.map { said(hook("PreToolUse", shell(it))) }

        advised.forEach { assertThat(it).contains("detekt in that command repeats analyzers that found no problems in the 1 source file") }
    }

    @Test
    fun `skips advice for apparent Gradle calls that request no tasks and for scripts it cannot read`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        val scratch = synced.base.resolve("scratch").createDirectories()
        synced.main.resolve("long.sh").writeText("./gradlew detekt\n" + "# filler\n".repeat(8_000))
        synced.main.resolve("moving.sh").writeText("cd \"\$(dirname \"\$0\")\"\n./gradlew detekt\n")
        scratch.resolve("away.sh").writeText("cd $scratch\n./gradlew detekt\n")
        scratch.resolve("gate").createDirectories()
        val commands =
            listOf(
                "G=git; \$G detekt",
                "\$G :app:detekt",
                "./gradlew test -x detekt -x :detekt-rules:test",
                "git commit -m \"run ./gradlew detekt before pushing\"",
                "grep -rn detekt . | head",
                "bash long.sh",
                "bash moving.sh",
                "bash $scratch/away.sh",
                "bash $scratch/gate",
                "bash missing.sh",
                "./gradlew detekt; echo 'unfinished",
            )

        commands.forEach { assertThat(hook("PreToolUse", shell(it))).isEqualTo(NOTHING) }
    }

    @Test
    fun `answers Gradle tasks if baseline edits affect only files changed on the branch`() {
        synced.main.resolve("config").createDirectories()
        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:C.kt:x</ID>\n<ID>Marked:Elsewhere.kt:y</ID>\n")
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "baseline")
        synced.report(synced.main, ROOT_PROJECT, BASELINED_PROJECT, emptyMap())
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:Elsewhere.kt:y</ID>\n")
        val own = said(hook("PreToolUse", GRADLE))
        synced.main.resolve("config/baseline.xml").writeText("<ID>Marked:C.kt:x</ID>\n")
        val others = hook("PreToolUse", GRADLE)

        assertThat(own).contains("detekt in that command repeats analyzers")
        assertThat(others).isEqualTo(NOTHING)
    }

    @Test
    fun `skips Gradle advice when git can't read the branch base`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)
        corrupt(synced.main, BEFORE)

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `skips Gradle task advice if its analyzer missed a file changed on the branch and logs the path`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(BROKEN)

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, detekt could not check $SOURCE")
    }

    @Test
    fun `skips Gradle task advice during a merge and logs why`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText(AFTER)
        synced.main.resolve(".git/MERGE_HEAD").writeText("")

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, a merge or rebase is unfinished")
    }

    @Test
    fun `answers lint requests for branches with edited and deleted XML resources but skips image-only changes`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        listOf(LAYOUT, IMAGE).forEach { synced.main.resolve(it).parent.createDirectories() }
        synced.main.resolve(OLD_LAYOUT).writeText(CLEAN_LAYOUT)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "layout")
        sync()
        branchFromHere()
        synced.main.resolve(OLD_LAYOUT).deleteExisting()
        synced.main.resolve(LAYOUT).writeText(CLEAN_LAYOUT)

        val advised = said(hook("PreToolUse", LINT_GRADLE))
        synced.main.resolve(IMAGE).writeText("not XML")
        val withImage = hook("PreToolUse", LINT_GRADLE)

        assertThat(advised).contains("lint in that command repeats analyzers that found no problems in the 1 source file this branch changes")
        assertThat(withImage).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, the branch changes $IMAGE")
    }

    @Test
    fun `after a resource deletion, reports lint findings in the remaining configurations`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        listOf(OLD_LAYOUT, WIDE_LAYOUT).forEach {
            synced.main.resolve(it).also { file -> file.parent.createDirectories() }.writeText(CLEAN_LAYOUT)
        }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "layouts")
        sync()
        branchFromHere()

        val whole = hook("PreToolUse", LINT_GRADLE)
        synced.main.resolve(OLD_LAYOUT).deleteExisting()
        val advised = said(hook("PreToolUse", LINT_GRADLE))

        assertThat(said(whole)).contains("found no problems")
        assertThat(advised).startsWith("entangler: the analyzers behind lint report these problems")
        assertThat(advised).endsWith("$WIDE_LAYOUT\n  1:1 lint MissingDefaultResource: has no default\n")
    }

    @Test
    fun `skips advice for lint tasks that check dependencies when the branch changes files elsewhere`() {
        val judging = LINTED.replace(""""agp": "9.5.1"""", """"agp": "9.5.1", "dependencies": true""")
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", judging), emptyMap())
        sync()
        branchFromHere()
        synced.main.resolve("shared/src").createDirectories().resolve("S.kt").writeText(CLEAN)

        assertThat(hook("PreToolUse", LINT_GRADLE)).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, the lint of :app also judges the projects it depends on, which the branch changes")
    }

    @Test
    fun `skips Gradle task advice after a build script change fails to sync and logs the unsynced build`() {
        sync()
        branchFromHere()
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)

        hook("PreToolUse", GRADLE)
        wirings.settle(synced.worktree, "app/src/C.kt", SYNC_LIMIT)
        val after = hook("PreToolUse", GRADLE)

        assertThat(after).isEqualTo(NOTHING)
        assertThat(parseObject(events.file.readLines().last())!!.obj("tasks")!!.str("verdict"))
            .isEqualTo("not checked, a build is not synced as the checkout is now")
    }

    @Test
    fun `skips Gradle advice when a file changed on the branch is unreadable`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN + "// filler\n".repeat(120_000))

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `returns the command to wait for sync when asked for Gradle tasks during a build script sync`() {
        sync()
        branchFromHere()
        synced.main.resolve("app/src/C.kt").writeText(CLEAN)
        synced.main.resolve("app/build.gradle").writeText("// app, changed\n")
        go.deleteExisting()

        val advised = said(hook("PreToolUse", GRADLE))

        assertThat(advised).contains("nothing can be said of what detekt would find")
        assertThat(advised).containsMatch("That took \\d+ s the last time and has run for \\d+ s\\.")
        assertThat(advised).contains("find in the source files this branch changes: ${home.launcher} check ${synced.main}\n")
        letSync()
        assertThat(wirings.syncing(synced.worktree, "app/src/C.kt")).isNull()
        assertThat(hook("PreToolUse", GRADLE)).contains("found no problems")
    }

    @Test
    fun `check on a directory checks files the branch changed under it`() {
        sync()
        branchFromHere()
        synced.main.resolve(OTHER).writeText(MARKED)
        val check = Check(Worktrees(Unwatched), wirings, scheduler)

        val printed = check.print(listOf(synced.main))

        assertThat(printed).contains("$OTHER\n")
        assertThat(printed).contains("2:1 Marked")
        assertThat(printed).doesNotContain(SOURCE)
        assertThat(check.print(listOf(synced.main.resolve("gradle")))).contains("the branch changes no file here that an analyzer covers")
    }

    @Test
    fun `check reports that the file does not exist`() {
        val missing = synced.main.resolve("Gone.kt")

        assertThat(Check(Worktrees(Unwatched), wirings, scheduler).print(listOf(missing))).startsWith("$missing: no such file\n")
    }

    @Test
    fun `analyzes files on read before any edit and ignores files outside checkouts`() {
        sync()
        val read = synced.main.resolve(OTHER).also { it.writeText(MARKED) }
        val outside = synced.base.resolve("Outside.kt").also { it.writeText(MARKED) }
        marked.plans.clear()

        val inside = hook("PostToolUse", ""","tool_name":"Read","tool_input":{"file_path":"$read"}""")
        val beyond = hook("PostToolUse", ""","tool_name":"Read","tool_input":{"file_path":"$outside"}""")
        settle()

        assertThat(listOf(inside, beyond)).containsExactly(NOTHING, NOTHING)
        assertThat(marked.plans.map { it.first }.distinct()).containsExactly(read)
        assertThat(holding(hook("Stop"))).isNull()
    }

    @Test
    fun `timed checks report per-analyzer findings and cache hits for supplied content even if disk differs`() {
        sync()
        val check = Check(Worktrees(Unwatched), wirings, scheduler)
        val file = synced.main.resolve(OTHER).toString()

        val first = CheckTimings.read(check.timings(file, MARKED))!!.analyses!!.single { it.analyzer == "detekt" }
        val again = CheckTimings.read(check.timings(file, MARKED))!!.analyses!!.single { it.analyzer == "detekt" }

        assertThat(first.outcome).isEqualTo("OK")
        assertThat(first.found.single()).startsWith("2:1 Marked ")
        assertThat(first.cached).isFalse()
        assertThat(first.totalMicros).isAtLeast(0)
        assertThat(again.cached).isTrue()
        assertThat(again.found).isEqualTo(first.found)
    }

    @Test
    fun `timed checks report paths outside checkouts and skip analysis`() {
        val outside = synced.base.resolve("Outside.kt")

        val timings = CheckTimings.read(Check(Worktrees(Unwatched), wirings, scheduler).timings(outside.toString(), MARKED))!!

        assertThat(timings.error).isEqualTo("$outside: not in a git checkout with a Gradle wrapper")
        assertThat(timings.analyses).isNull()
    }

    @Test
    fun `skips Gradle advice when the list of new files is incomplete`() {
        sync()
        branchFromHere()
        val added = synced.main.resolve("added").createDirectories()
        repeat(5_001) { added.resolve("$it.txt").writeText("") }

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `gives no Gradle advice when files have findings the branch didn't introduce`() {
        sync()
        branchFromHere()
        synced.main.resolve(SOURCE).writeText("$BEFORE\nclass Added\n")

        assertThat(hook("PreToolUse", GRADLE)).isEqualTo(NOTHING)
    }

    @Test
    fun `lists covered Gradle tasks once at session start in a synced checkout`() {
        sync()

        val started = said(hook("SessionStart"))

        assertThat(started).contains("the analyzers behind the Gradle tasks detekt check each source file you change")
        assertThat(started).doesNotContain("lint")
        assertThat(started).doesNotContain("Compiler errors")
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `tells the session that compiler errors are also reported when detekt tasks resolve types`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()

        val started = said(hook("SessionStart"))

        assertThat(started).contains(
            "by name. Compiler errors in the Kotlin files you change are reported the same way, so compile through Gradle only to " +
                "check other files that use what you changed. To verify in seconds"
        )
    }

    @Test
    fun `explains lint coverage limits at session start when the checkout runs lint`() {
        synced.report(synced.main, ROOT_PROJECT, APP_PROJECT.replace(""""tasks": {""", LINTED), emptyMap())
        sync()

        assertThat(said(hook("SessionStart")))
            .contains("One exception: lint here reads Kotlin files, a module's own build scripts and its XML resources")
    }

    @Test
    fun `shows guidance at the first prompt after sync if the session started before sync`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("SessionStart")).isEqualTo(NOTHING)
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        hook("PostToolUse", EDIT)
        letSync()
        val prompted = said(hook("UserPromptSubmit"))

        assertThat(prompted).contains("the analyzers behind the Gradle tasks detekt check each source file you change")
    }

    @Test
    fun `counts findings reported to the session and those still present`() {
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        letSync()
        hook("Stop")

        val report = Report.render(events.file).lines().map { it.trim().replace(Regex(" +"), " ") }

        assertThat(report).containsAtLeast(
            "events 2, sessions 1",
            "findings told to the agent: 1, withheld as unreliable: 0",
            "1 detekt Marked",
            "turn ends 1, blocked 1, findings fixed before the turn ended 0, still present 1",
        )
    }

    @Test
    fun `counts a finding as fixed if it is gone at the end of a later turn`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        hook("Stop")
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", EDIT)
        hook("Stop")

        assertThat(Report.render(events.file)).contains("turn ends 2, blocked 1, findings fixed before the turn ended 1, still present 1")
    }

    @Test
    fun `format and check commands pass paths with spaces as a single argument`() {
        sync()
        synced.main.resolve(SPACED).writeText("class TwoWords \n")

        val edited = hook("PostToolUse", SPACED_EDIT)
        settle()
        val told = edited + hook("UserPromptSubmit")

        assertThat(told).contains("To format: ${home.launcher} format '${synced.main.resolve(SPACED)}'")
        assertThat(holding(hook("Stop"))).isEqualTo(naming("'$SPACED'"))
    }

    @Test
    fun `uses absolute paths for files outside the session's working directory`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        val stop = CLAUDE.event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s","cwd":"${synced.main.resolve("gradle")}"}""")!!)!!

        assertThat(guidance.handle(stop).hold).isEqualTo(naming(synced.main.resolve(SOURCE).toString()))
    }

    @Test
    fun `reports a subagent's edit only to that subagent`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT + BY_A)
        settle()

        val own = hook("PostToolUse", SEARCH)
        val subagent = edited + hook("PostToolUse", SEARCH + BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(subagent).contains("3:1 detekt Marked")
        assertThat(parseObject(events.file.readLines().last())!!.str("agent")).isEqualTo("a")
    }

    @Test
    fun `plans the event file on the calling thread and other session files in that checkout off-thread`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT + BY_B)
        synced.main.resolve(SOURCE).writeText(AFTER)
        settle()
        marked.plans.clear()

        hook("PostToolUse", EDIT + BY_A)
        settle()

        val here = marked.plans.filter { it.second === Thread.currentThread() }.map { it.first }.distinct()
        val elsewhere = marked.plans.filter { it.second !== Thread.currentThread() }.map { it.first }.distinct()
        assertThat(here).containsExactly(synced.main.resolve(SOURCE))
        assertThat(elsewhere).containsExactly(synced.main.resolve(OTHER))
    }

    @Test
    fun `edits in one checkout skip replanning in the session's other checkouts`() {
        sync()
        val there = linkedTo(synced.main).root.resolve(SOURCE)
        there.writeText(AFTER)
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"$there","old_string":"a","new_string":"b"}""" + BY_A)
        settle()
        marked.plans.clear()
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", CALLER_EDIT + BY_B)
        settle()

        assertThat(marked.plans.map { it.first }.distinct()).containsExactly(synced.main.resolve(OTHER))
    }

    @Test
    @Timeout(60)
    fun `answers the main agent while a subagent waits for analysis of its file before exiting`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        settle()
        synced.main.resolve(SOURCE).writeText(LONGER)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val ended = CompletableFuture.supplyAsync { hook("SubagentStop", BY_A) }
        marked.waiting.acquire()

        val own = hook("PostToolUse", SEARCH)
        val answered = ended.isDone
        gate.countDown()

        assertThat(own).isEqualTo(NOTHING)
        assertThat(answered).isFalse()
        assertThat(holding(ended.join())).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `blocks the turn for the main agent's files but skips files owned by active subagents`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        val alone = hook("Stop")
        val listed = hook("Stop", ""","background_tasks":[{"id":"a","type":"subagent","status":"running"}]""")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)

        assertThat(alone).isEqualTo(NOTHING)
        assertThat(listed).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER))
    }

    @Test
    fun `blocks a subagent once for its own files`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        val first = hook("SubagentStop", BY_A)
        val second = hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(first).isEqualTo("""{"hookSpecificOutput":{"hookEventName":"SubagentStop","additionalContext":"${naming(SOURCE)}"}}""")
        assertThat(second).isEqualTo(NOTHING)
    }

    @Test
    fun `reports a stopped subagent's remaining findings once on the main agent's next tool call`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        val edited = hook("PostToolUse", EDIT + BY_A)
        settle()
        assertThat(edited + hook("PostToolUse", SEARCH + BY_A)).contains("3:1 detekt Marked")
        assertThat(holding(hook("SubagentStop", BY_A))).isNotNull()
        hook("SubagentStop", BY_A + ENDING_AGAIN)

        val next = said(hook("PostToolUse", SEARCH))

        assertThat(next).contains("$SOURCE\n  3:1 detekt Marked")
        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
    }

    @Test
    fun `a stopped subagent's remaining findings block the main turn`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        assertThat(hook("Stop")).isEqualTo(NOTHING)

        hook("SubagentStop", BY_A + ENDING_AGAIN)

        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `treats a subagent as stopped when it leaves the running list`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)

        assertThat(holding(hook("Stop", ""","background_tasks":[]"""))).isEqualTo(naming(SOURCE))
    }

    @Test
    fun `blocks each subagent for its own file and the main agent for both files after both stop`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT + BY_B)

        val first = holding(hook("SubagentStop", BY_A))
        hook("SubagentStop", BY_A + ENDING_AGAIN)
        val between = holding(hook("Stop"))
        val second = holding(hook("SubagentStop", BY_B))
        hook("SubagentStop", BY_B + ENDING_AGAIN)

        assertThat(first).isEqualTo(naming(SOURCE))
        assertThat(between).isEqualTo(naming(SOURCE))
        assertThat(second).isEqualTo(naming(OTHER))
        assertThat(holding(hook("Stop")))
            .contains("2 files have static-analysis findings from this session. Run ${home.launcher} check $SOURCE $OTHER and")
    }

    @Test
    fun `attributes shell edits to the subagent that ran the command`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = hook("Stop")
        val told = said(hook("PreToolUse", SHELL + BY_A))

        assertThat(own).isEqualTo(NOTHING)
        assertThat(told).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(OTHER))
    }

    @Test
    fun `a subagent takes ownership of the parent agent's file when its shell command edits it`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", EDIT.replace(SOURCE, OTHER))
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = hook("Stop")
        val told = said(hook("PreToolUse", SHELL + BY_A))

        assertThat(own).isEqualTo(NOTHING)
        assertThat(told).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `a subagent owns files its shell command edits in another checkout of the same session`() {
        sync()
        hook("SessionStart")
        val there = linkedTo(synced.main).root
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"${there.resolve(SOURCE)}","old_string":"a","new_string":"b"}""")
        hook("PreToolUse", SHELL + BY_A)
        there.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL + BY_A)
        looked()

        val own = hook("Stop")
        val held = hook("SubagentStop", BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(held).contains(OTHER)
    }

    @Test
    fun `at turn end a subagent owns edits from its still-running shell command`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SEARCH)

        val own = hook("Stop")
        hook("PostToolUse", SHELL + BY_A)

        assertThat(own).isEqualTo(NOTHING)
        assertThat(holding(hook("SubagentStop", BY_A))).isEqualTo(naming(OTHER))
    }

    @Test
    fun `the main agent owns its shell edits after the subagent's command finishes`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SHELL + BY_A)
        looked()
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(hook("SubagentStop", BY_A)).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER))
    }

    @Test
    fun `skips wiring at turn end for checkouts the session never edited`() {
        sync()
        hook("SessionStart")
        val there = visited()
        logic.changed(there)
        val gate = CountDownLatch(1)
        logic.covering = {
            if (there in it) {
                gate.await()
            }
        }

        val ended = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { hook("Stop") } }
        gate.countDown()

        assertThat(ended.getOrThrow()).isEqualTo(NOTHING)
    }

    @Test
    fun `turn end times out on slow git queries, names the checkouts and processes them later`() {
        sync()
        hook("SessionStart")
        val slow = listOf(visited(), visited())
        slow.first().resolve(OTHER).writeText(MARKED)
        val gate = CountDownLatch(1)
        reading = {
            if (it in slow) {
                gate.await()
            }
        }

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop", guidance = brief())) } }
        gate.countDown()
        looked()

        assertThat(held.getOrThrow()).isEqualTo(unread(slow[0], slow[1]))
        assertThat(holding(hook("Stop"))).isEqualTo(naming(slow.first().resolve(OTHER).toString()))
    }

    @Test
    fun `turn end names checkouts whose wiring timed out and processes them later`() {
        sync()
        hook("SessionStart")
        val there = visited()
        there.resolve(OTHER).writeText(MARKED)
        logic.changed(there)
        val gate = CountDownLatch(1)
        logic.covering = {
            if (there in it) {
                gate.await()
            }
        }

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop", guidance = brief())) } }
        gate.countDown()
        looked()

        assertThat(held.getOrThrow()).isEqualTo(unread(there))
        assertThat(holding(hook("Stop"))).isEqualTo(naming(there.resolve(OTHER).toString()))
    }

    @Test
    fun `turn end blocked by findings also names the unreadable checkout`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val there = visited()
        val gate = CountDownLatch(1)
        reading = {
            if (it == there) {
                gate.await()
            }
        }

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop", guidance = brief())) } }
        gate.countDown()

        assertThat(held.getOrThrow()).isEqualTo("${naming(SOURCE)}\n${unread(there)}")
    }

    @Test
    fun `blocks turn end immediately if the previous sync took longer than the remaining time`() {
        lasting = Duration.ofMinutes(10)
        changeBuild()
        lasting = Duration.ZERO
        hook("PostToolUse", EDIT)
        settle()

        val held = assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop")) }

        assertThat(held).contains("That took 60")
        assertThat(held).endsWith(
            "Before you finish, run this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
    }

    @Test
    fun `blocks turn end when planning times out, names the file and counts it as pending`() {
        sync()
        synced.main.resolve(SOURCE).writeText("$BEFORE// more\n")
        hook("PostToolUse", EDIT)
        settle()
        val gate = CountDownLatch(1)
        marked.planning = gate

        val ended = runCatching { holding(hook("Stop", guidance = brief())) }
        gate.countDown()

        assertThat(ended.getOrThrow()).isEqualTo(
            "entangler: static analysis of $SOURCE is not finished, so what it finds is not known yet. Before you finish, run " +
                "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
        assertThat(events.file.readLines().last()).contains("\"pending\":1,")
        assertThat(events.file.readLines().last()).contains("\"blocked\":true")
    }

    @Test
    fun `a known finding blocks turn end immediately and the reply names the file still under analysis`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)
        marked.waiting.acquire()

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop")) } }
        gate.countDown()

        assertThat(held.getOrThrow()).isEqualTo(
            "${naming(SOURCE)}\nentangler: static analysis of $OTHER is not finished, so what it finds is not known yet. Before you " +
                "finish, run this, which waits for it and then prints what the analyzers find: ${home.launcher} check $OTHER\n"
        )
    }

    @Test
    fun `reads a shared fact once per turn end across all files in the session`() {
        sync()
        hook("SessionStart")
        val files = (1..30).map { "app/src/File$it.kt" }
        files.forEach { synced.main.resolve(it).writeText(CLEAN) }
        hook("PostToolUse", SHELL)
        looked()
        marked.plans.clear()
        marked.reads.set(0)

        val first = hook("Stop")
        settle()
        val once = marked.reads.get()
        val planned = marked.plans.map { it.first }.distinct()
        val second = hook("Stop")
        settle()

        assertThat(listOf(first, second)).containsExactly(NOTHING, NOTHING)
        assertThat(planned).containsExactlyElementsIn(files.map { synced.main.resolve(it) })
        assertThat(once).isEqualTo(1)
        assertThat(marked.reads.get()).isEqualTo(2)
        assertThat(events.file.readLines().last()).contains("\"unread\":0,\"replanned\":30,")
    }

    @Test
    fun `names the checkout and leaves its session files untouched when wiring times out at turn end`() {
        sync()
        hook("SessionStart")
        val there = linkedTo(synced.main).root
        there.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"${there.resolve(SOURCE)}","old_string":"a","new_string":"b"}""")
        settle()
        hook("PostToolUse", shell("git -C $there status"))
        looked()
        val gate = CountDownLatch(1)
        val looking = CountDownLatch(1)
        logic.covering = {
            if (there in it) {
                looking.countDown()
                gate.await()
            }
        }
        val changed = CompletableFuture.runAsync { logic.changed(there) }
        looking.await()

        val held = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { holding(hook("Stop", guidance = brief())) } }
        gate.countDown()
        changed.join()

        assertThat(held.getOrThrow()).isEqualTo(unread(there))
        assertThat(holding(hook("Stop"))).isEqualTo(naming(there.resolve(SOURCE).toString()))
    }

    @Test
    fun `reports unfinished analysis at turn end, skips the next wait and reports it again after an edit`() {
        sync()
        val unfinished = { file: String ->
            "entangler: static analysis of $file is not finished, so what it finds is not known yet. Before you finish, run " +
                "this, which waits for it and then prints what the analyzers find: ${home.launcher} check $file\n"
        }
        val gate = CountDownLatch(1)
        marked.gate = gate
        synced.main.resolve(SOURCE).writeText("$BEFORE// more\n")
        hook("PostToolUse", EDIT)
        marked.waiting.acquire()

        val first = holding(hook("Stop", guidance = brief()))
        val second = runCatching { assertTimeoutPreemptively(Duration.ofSeconds(60)) { hook("Stop") } }
        val passed = events.file.readLines().last()
        synced.main.resolve(SOURCE).writeText("$BEFORE// more still\n")
        hook("PostToolUse", EDIT)
        val third = holding(hook("Stop", guidance = brief()))
        gate.countDown()

        assertThat(first).isEqualTo(unfinished(SOURCE))
        assertThat(second.getOrThrow()).isEqualTo(NOTHING)
        assertThat(passed).contains("\"blocked\":false")
        assertThat(passed).contains("\"unfinished\":1,")
        assertThat(third).isEqualTo(unfinished(SOURCE))
    }

    @Test
    fun `repeated analyzer failures block turn end only once while the file stays unchanged`() {
        sync()
        marked.failing = true
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        val ends = (1..3).map { holding(hook("Stop")) }

        assertThat(ends.first()).startsWith("entangler: static analysis could not be completed here for $SOURCE: the tool could not run.")
        assertThat(ends.drop(1)).containsExactly(null, null)
    }

    @Test
    fun `drops a file from the session when its contents match the original`() {
        sync()
        hook("PreToolUse", EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        marked.plans.clear()
        synced.main.resolve(SOURCE).writeText(BEFORE)

        val restored = hook("Stop")
        settle()
        val planned = marked.plans.toList()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        val changed = holding(hook("Stop"))

        assertThat(restored).isEqualTo(NOTHING)
        assertThat(changed).isEqualTo(naming(SOURCE))
        assertThat(planned).isEmpty()
    }

    @Test
    fun `assigns a change during a subagent run to the subagent unless the main agent's command wrote it`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SEARCH + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)

        val own = hook("Stop")
        settle()
        val held = holding(hook("SubagentStop", BY_A))

        assertThat(own).isEqualTo(NOTHING)
        assertThat(held).isEqualTo(naming(OTHER))
    }

    @Test
    fun `waits while two subagents run and assigns the change to the last one to stop`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SEARCH + BY_A)
        hook("PostToolUse", SEARCH + BY_B)
        synced.main.resolve(OTHER).writeText(MARKED)

        val own = hook("Stop")
        settle()
        val first = hook("SubagentStop", BY_A)
        val last = holding(hook("SubagentStop", BY_B))

        assertThat(listOf(own, first)).containsExactly(NOTHING, NOTHING)
        assertThat(last).isEqualTo(naming(OTHER))
    }

    @Test
    fun `main agent takes unassigned subagent changes once all subagents stop`() {
        sync()
        hook("SessionStart")
        hook("PostToolUse", SEARCH + BY_A)
        synced.main.resolve(OTHER).writeText(MARKED)

        val own = hook("Stop")
        settle()
        val ended = hook("SubagentStop", BY_A + ENDING_AGAIN)
        val held = holding(hook("Stop"))

        assertThat(listOf(own, ended)).containsExactly(NOTHING, NOTHING)
        assertThat(held).isEqualTo(naming(OTHER))
    }

    @Test
    fun `logs step durations and file count at turn end`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        hook("Stop")

        val steps = Regex(""""steps":\{"scans":\d+,"wiring":\d+,"planning":\d+,"sync":\d+,"gather":\d+,"files":1}""")
        assertThat(steps.containsMatchIn(events.file.readLines().last())).isTrue()
    }

    @Test
    fun `logs which kinds of lines blocked the turn from ending`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop")
        val findings = events.file.readLines().last()
        marked.failing = true
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", EDIT)
        settle()

        hook("Stop")

        assertThat(findings).contains(""""heard":true,"held":false,"hold":["findings"],"analyses"""")
        assertThat(events.file.readLines().last()).contains(""""heard":true,"held":false,"hold":["unanalyzed"],"analyses"""")
    }

    @Test
    fun `logs the previous block without listing any lines on the second attempt to end the turn`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        hook("Stop", ENDING_AGAIN)

        assertThat(events.file.readLines().last()).contains(""""heard":true,"held":true,"analyses"""")
    }

    @Test
    fun `logs the message types in each reply`() {
        sync()
        hook("SessionStart")
        val started = events.file.readLines().last()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        hook("PostToolUse", SEARCH)

        val told = events.file.readLines().takeLast(2).filter { """"told":[]""" !in it }
        assertThat(started).contains(""""heard":true,"notices":["standing"],"analyses"""")
        assertThat(told.single()).contains(""""heard":true,"notices":["findings"],"analyses"""")
    }

    @Test
    fun `logs a reply as unheard when the event was handled too late`() {
        sync()
        val late =
            Guidance(
                Worktrees(Unwatched),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                settings,
                stats,
                home.launcher,
                Duration.ZERO,
                clock,
                stamps,
                read,
                ticks,
            )
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT, guidance = late)
        settle()

        val reply = hook("Stop", guidance = late)

        assertThat(reply).isEqualTo(NOTHING)
        assertThat(events.file.readLines().last()).contains(""""heard":false,"held":false,"analyses"""")
    }

    @Test
    fun `sends no guidance and records nothing when the mode is off`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        settings.mode("off")

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(events.file.exists()).isFalse()
    }
}
