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

package com.toasttab.entangler.guidance

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.Deadline
import com.toasttab.entangler.Deadlines
import com.toasttab.entangler.FileClock
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.GRADLE_STAND_IN
import com.toasttab.entangler.Journal
import com.toasttab.entangler.Never
import com.toasttab.entangler.SPANS
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Span
import com.toasttab.entangler.Stats
import com.toasttab.entangler.SyncedRepository
import com.toasttab.entangler.USER_HOME
import com.toasttab.entangler.Unwatched
import com.toasttab.entangler.Watch
import com.toasttab.entangler.Watching
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.builtIn
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.gitOutput
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.antigravity.Antigravity
import com.toasttab.entangler.harness.claude.ClaudeCode
import com.toasttab.entangler.harness.codex.Codex
import com.toasttab.entangler.linkedTo
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.SETTLE
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.Looking
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readDeleted
import com.toasttab.entangler.workspace.readDiffering
import com.toasttab.entangler.workspace.readHead
import com.toasttab.entangler.workspace.readSurvey
import org.junit.jupiter.api.AfterEach
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal const val SOURCE = "app/src/A.kt"
internal const val BEFORE = "class A {\n    val old = name!!\n}\n"
internal const val AFTER = "class A {\n    val old = name!!\n    val new = other!!\n}\n"
internal const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle", "tasks": {"detekt": ["detekt"]}}"""
internal const val APP_PROJECT = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "tasks": {"detekt": ["detekt"]}}"""
internal const val BASELINED_PROJECT =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "tasks": {"detekt": ["detekt"]}, "sections": {"detekt": {"version": "2.0.0", "plugins": [],
        "tasks": [{"name": "detekt", "typed": false, "checked": true, "configs": [], "baseline": "config/baseline.xml"}]}}}"""
internal const val EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$SOURCE","old_string":"a","new_string":"b"}"""
internal const val LONGER = "class A {\n    val old = name!!\n    val new = other!!\n    val more = third!!\n}\n"
internal const val PROPOSAL =
    ""","tool_name":"Edit","tool_input":{"file_path":"$SOURCE","old_string":"    val new = other!!\n","new_string":"    val new = other!!\n    val more = third!!\n"}"""
internal const val OTHER = "app/src/B.kt"
internal const val MARKED = "class B {\n    val b = name!!\n}\n"
internal const val CLEAN = "class C\n"
internal const val CALLER = "class B {\n    fun use() {\n        ignored()\n    }\n}\n"
internal const val CALLER_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$OTHER","old_string":"a","new_string":"b"}"""
internal const val BROKEN = "class A {\n    val old = name!!\n    broken\n}\n"
internal const val SHELL = ""","tool_name":"Bash","tool_input":{"command":"python3 rewrite.py"}"""
internal const val SEARCH = ""","tool_name":"Grep","tool_input":{"pattern":"name"}"""
internal const val LATER = "app/src/Later.kt"
internal const val GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew detekt"}"""
internal const val SPACED = "app/src/Two Words.kt"
internal val TWENTY = "class A {\n" + "    val a = name!!\n".repeat(20) + "}\n"
internal val CLAUDE = ClaudeCode()
internal val CODEX = Codex()
internal val AGY = Antigravity()
internal const val AGY_SHELL = ""","toolCall":{"name":"run_command","args":{"CommandLine":"python3 rewrite.py"}}"""
internal val SYNC_LIMIT = Duration.ofMinutes(2)
internal val IDLE = Duration.ofMinutes(20)
internal const val IGNORING = "class A {\n    fun use() {\n        ignored()\n    }\n}\n"
internal const val UNCOMPILED = "class A {\n    broken\n}\n"
internal const val DEBUG_ONLY = "class A {\n    fun use() {\n        onlyDebug()\n    }\n}\n"
internal const val LISTING = "class A {\n    fun use() {\n        listing()\n    }\n}\n"
internal const val ELSEWHERE = "lib/src/C.kt"
internal const val ELSEWHERE_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$ELSEWHERE","old_string":"a","new_string":"b"}"""
internal const val LACKING = "class A {\n    val fixture = Fixture()\n}\n"
internal val FIXTURES = Unbuilt("lib", "debug test fixtures", emptyList(), ":lib:compileDebugTestFixturesKotlin", "")
internal const val HARDCODED = "class A {\n    fun use() {\n        mistyped()\n        hardcoded()\n    }\n}\n"
internal const val UNHARDCODED = "class A {\n    // hardcoded\n}\n"
internal const val STALE_SOURCE = "lib/src/Stale.kt, which declares Stale"
internal const val MISTYPED = "class A {\n    fun use() {\n        mistyped()\n    }\n}\n"
internal const val TYPED_PROJECT =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": []}, "sections": {"lint": {"agp": "9.5.1"}}, "tasks": {"detektMain": ["detekt-tr"]}}"""
internal const val TYPED_GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew detektMain"}"""
internal const val LINTED = """"compile": {"models": []}, "sections": {"lint": {"agp": "9.5.1"}}, "tasks": {"lint": ["lint"], """
internal const val LINT_GRADLE = ""","tool_name":"Bash","tool_input":{"command":"./gradlew lint"}"""
internal const val LAYOUT = "app/src/main/res/layout/screen.xml"
internal const val OLD_LAYOUT = "app/src/main/res/layout/old.xml"
internal const val IMAGE = "app/src/main/res/drawable-hdpi/icon.png"
internal const val MARKED_LAYOUT = "<merge>\n    <!-- name!! -->\n</merge>\n"
internal const val CLEAN_LAYOUT = "<merge/>\n"
internal const val WIDE_LAYOUT = "app/src/main/res/layout-land/old.xml"

internal fun asserted(line: Int): String =
    "$line:1 detekt Marked: asserts a value is not null"

internal fun lines(said: String): List<Int> =
    said.lines().filter { "detekt Marked" in it }.map { it.trim().substringBefore(':').toInt() }
internal const val BY_A = ""","agent_id":"a""""
internal const val BY_B = ""","agent_id":"b""""
internal const val ENDING_AGAIN = ""","stop_hook_active":true"""
internal const val SPACED_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$SPACED","old_string":"a","new_string":"b"}"""

internal class Marked(
    private val wirings: Wirings
) : Analyzer {
    override val id = "detekt"

    @Volatile
    var able = true

    @Volatile
    var builders = emptyList<String>()

    @Volatile
    var strict = true

    @Volatile
    var whole = false

    @Volatile
    var rebuilding = false

    @Volatile
    var silent = false

    @Volatile
    var watch: Path? = null

    val outrun = AtomicInteger()

    val outran = AtomicInteger()

    @Volatile
    var failing = false

    val released = CopyOnWriteArrayList<String>()

    val plans = CopyOnWriteArrayList<Pair<Path, Thread>>()

    val onlyRead = CopyOnWriteArrayList<Path>()

    @Volatile
    var gate: CountDownLatch? = null

    val waiting = Semaphore(0)

    @Volatile
    var crash: Error? = null

    @Volatile
    var planning: CountDownLatch? = null

    val held = Semaphore(0)

    val shared = Fresh<String, Int>(SPANS, Duration.ZERO)
    val reads = AtomicInteger()

    @Volatile
    var concerned: (Target, String) -> Boolean = { _, _ -> true }

    val spans = CopyOnWriteArrayList<Span?>()

    val setups = CopyOnWriteArrayList<Pair<Wiring, Thread>>()

    override fun release(environments: Collection<String>): Int {
        released += environments
        return environments.size
    }

    override fun reads(target: Target, changed: String): Boolean =
        concerned(target, changed)

    override fun plan(target: Target): Plan {
        plans += target.checkout.root.resolve(target.relPath) to Thread.currentThread()
        if (target.read) {
            onlyRead.add(target.checkout.root.resolve(target.relPath))
        }
        planning?.let {
            held.release()
            it.await()
        }
        crash?.let { throw it }
        spans += SPANS.current()
        shared.get("rules") { reads.incrementAndGet() }
        val wiring = wirings.of(target.checkout as Worktree)
        synchronized(setups) {
            if (setups.none { it.first === wiring }) {
                setups += wiring to Thread.currentThread()
            }
        }
        return if (wiring.models.isEmpty()) {
            Plan.NotApplicable
        } else if (!able) {
            Plan.Skip("classpath", "nothing is built yet", builders)
        } else {
            val strict = strict
            Plan.Run("marked $strict", Plan.Session("marked", "marked", listOf("marked"))) {
                gate?.let {
                    waiting.release()
                    it.await()
                }
                if (rebuilding) {
                    return@Run Verdict(
                        Outcome.FAILED,
                        emptyList(),
                        "a build was rewriting the classes",
                        unsettled = true,
                        watch = watch,
                        unanswered = silent,
                    )
                }
                if ("!!" in target.content && outrun.getAndUpdate { if (it > 0) it - 1 else it } != 0) {
                    outran.incrementAndGet()
                    return@Run Verdict(Outcome.FAILED, emptyList(), "Other.kt was written", unsettled = true, outrun = true)
                }
                if (failing) {
                    return@Run Verdict(Outcome.FAILED, emptyList(), "the tool could not run")
                }
                if ("unparsed" in target.content) {
                    return@Run Verdict(Outcome.FAILED, emptyList(), "could not parse it")
                }
                Verdict(
                    if ("broken" in target.content) Outcome.DEGRADED else Outcome.OK,
                    target.content.lines().mapIndexedNotNull { index, line ->
                        when {
                            "!!" in line && strict -> Finding("detekt", "Marked", "asserts a value is not null", index + 1, 1)
                            line.endsWith(" ") -> Finding("detekt", UNFORMATTED, "ends in a space", index + 1, 1)
                            else -> null
                        }
                    },
                    whole = whole
                )
            }
        }
    }
}

internal class Defaults : Analyzer {
    override val id = "lint"

    @Volatile
    var concerned: (Target, String) -> Boolean = { _, _ -> true }

    override fun reads(target: Target, changed: String): Boolean =
        concerned(target, changed)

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
        if ("hardcoded" in target.content) {
            return Plan.Run("hardcoded", null) {
                Verdict(
                    Outcome.OK,
                    target.content.lines().mapIndexedNotNull { index, line ->
                        if ("hardcoded()" in line) Finding("lint", "Hardcoded", "names a currency", index + 1, 1) else null
                    }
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

internal class Typed(
    private val wirings: Wirings
) : Analyzer {
    override val id = "detekt-tr"

    @Volatile
    var on = false

    @Volatile
    var beside: Path? = null

    @Volatile
    var concerned: (Target, String) -> Boolean = { _, _ -> true }

    override fun reads(target: Target, changed: String): Boolean =
        concerned(target, changed)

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
                } else if ("Stale()" in target.content) {
                    Verdict(Outcome.DEGRADED, emptyList(), "not analyzed yet", unbuilt = listOf(FIXTURES.copy(behind = STALE_SOURCE)))
                } else if ("onlyDebug()" in target.content) {
                    val module = target.relPath.substringBefore('/')
                    val unchecked = Unchecked(module, listOf("compiler errors for release"), ":$module:compileReleaseKotlin")
                    Verdict(
                        Outcome.OK,
                        emptyList(),
                        "not checked for release: the release classes of $module are not built here",
                        unchecked = unchecked
                    )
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

internal class Paused : Watching {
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

internal class Refusing(
    directory: Path
) : Journal(directory, "events") {
    @Volatile
    var full = false

    @Volatile
    var appending: () -> Unit = {}

    override fun append(line: String) {
        appending()
        if (full) {
            throw IOException("Too many open files")
        }
        super.append(line)
    }
}

internal class Ticks : Deadlines {
    private val tasks = CopyOnWriteArrayList<() -> Unit>()

    override fun after(delay: Duration, task: () -> Unit): Deadline {
        check(delay == SETTLE)
        tasks += task
        return Deadline {}
    }

    val waiting: Int
        get() = tasks.size

    fun pass() {
        tasks.removeAt(0)()
    }
}

private val unheld: (Path) -> Unit = {}

internal abstract class GuidanceSetup(
    protected val temporary: Path
) {
    protected val logic = Paused()

    @Volatile
    protected var git: (Path, List<String>) -> String? = ::gitOutput
    protected val synced =
        SyncedRepository(temporary).also {
            it.watching = logic
            it.asked = { root, arguments -> git(root, arguments) }
        }
    protected val home = synced.home
    protected val go = synced.base.resolve("go")

    @Volatile
    protected var lasting = Duration.ZERO

    @Volatile
    protected var moved = Duration.ZERO
    protected val gradle =
        SyncRunner { command, directory, output, limit, stop ->
            GradleProcess.run(command, directory, output, limit, stop).also { moved += lasting }
        }
    protected val wirings = synced.wirings(gradle, { Instant.now() + moved }) {}
    protected val settings = Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "120000"))
    protected val stats = Stats(Journal(home.logs, "stats"), InstantSource.system()) { _, _ -> }
    protected val marked = Marked(wirings)
    protected val typed = Typed(wirings)
    protected val defaults = Defaults()
    protected val scheduler =
        Scheduler(
            analyzers = listOf(marked, typed, defaults),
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
    protected val events = Refusing(home.logs)

    protected val failures = CopyOnWriteArrayList<String>()
    protected val failed: (String, Throwable) -> Unit = { where, failure -> failures += "$where: $failure" }

    @Volatile
    protected var ahead = Duration.ZERO

    @Volatile
    protected var frozen: Duration? = null
    protected val steady = { frozen ?: (monotonic() + ahead) }

    protected var time: Instant? = null
    protected val clock = InstantSource { time ?: Instant.now() }
    protected val written = FileClock(temporary.resolve("stamps").createDirectories().resolve("stamp"))
    protected val stamps = InstantSource { time ?: written.instant() }

    @Volatile
    protected var reading: (Path) -> Unit = {}

    @Volatile
    protected var entering: (Path) -> Unit = unheld

    @Volatile
    protected var deleting: (Path, String) -> List<String>? = ::readDeleted

    @Volatile
    protected var heading: (Path) -> String? = ::readHead

    @Volatile
    protected var tracing: CountDownLatch? = null

    protected val traced = Semaphore(0)

    @Volatile
    protected var committed: (Path, String, List<String>) -> Map<String, String>? = ::readCommitted
    protected val read =
        Looking(
            { root ->
                entering(root)
                readDiffering(root)
            },
            { root, since, entered, differed, seen ->
                reading(root)
                readSurvey(root, since, entered, differed, seen)
            },
            { root, revision, paths ->
                tracing?.let {
                    traced.release()
                    it.await()
                }
                committed(root, revision, paths)
            },
            { root, base -> deleting(root, base) },
            { root -> heading(root) },
        )
    protected val ticks = Ticks()
    private var pointed = ""
    private var links = 0
    protected val sessions = Sessions(Duration.ofHours(1), IDLE, steady, clock, Never, scheduler::released)
    protected val guidance =
        Guidance(
            SPANS,
            Worktrees(SPANS, Unwatched, USER_HOME),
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
            steady,
            ticks,
            failed,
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

    protected fun branchFromHere() {
        synced.git("update-ref", "refs/remotes/origin/main", "HEAD")
        synced.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    }

    protected fun hook(
        name: String,
        more: String = "",
        harness: Harness = CLAUDE,
        session: String = "s",
        guidance: Guidance = this.guidance,
        cwd: Path = synced.main,
    ): String {
        val event = harness.event(HookPayload.read("""{"hook_event_name":"$name","session_id":"$session","cwd":"$cwd"$more}""")!!)!!
        val reply = harness.reply(event, guidance.handle(event))
        if (entering === unheld) {
            guidance.entered(session)
        }
        return reply
    }

    protected fun changeBuild() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        go.deleteExisting()
        synced.main.resolve("app/build.gradle").writeText("// app, with another dependency\n")
        synced.main.resolve(SOURCE).writeText(IGNORING)
    }

    protected fun letSync() {
        go.writeText("")
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        assertThat(wirings.of(synced.worktree).models).isNotEmpty()
    }

    protected fun sync() {
        go.writeText("")
        wirings.sync(synced.worktree)
    }

    protected fun settle() {
        guidance.settle()
        scheduler.settle()
    }

    protected fun looked() {
        guidance.settle("s")
        settle()
    }

    protected fun glance() {
        hook("PostToolUse", SHELL)
        looked()
    }

    protected fun peek() {
        hook("PostToolUse", SHELL)
        guidance.settle("s")
    }

    protected fun planned(ending: Guidance, more: String = ""): String {
        frozen = steady()
        val gate = CountDownLatch(1)
        marked.planning = gate
        val ended = CompletableFuture.supplyAsync { hook("Stop", more, guidance = ending) }
        val planning = CompletableFuture.runAsync { marked.held.acquire() }
        CompletableFuture.anyOf(planning, ended.handle { _, _ -> }).join()
        val began = planning.isDone
        marked.planning = null
        gate.countDown()
        if (!began) {
            marked.held.release()
            planning.join()
        }
        ending.settle()
        frozen = null
        check(began) { "the turn's end planned no file, so its wait began when it did" }
        return ended.join()
    }

    protected fun brief(more: Map<String, String> = emptyMap()): Guidance =
        Guidance(
            SPANS,
            Worktrees(SPANS, Unwatched, USER_HOME),
            wirings,
            scheduler,
            builtIn,
            sessions,
            events,
            Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "1000") + more),
            stats,
            home.launcher,
            Duration.ofHours(1),
            clock,
            stamps,
            read,
            steady,
            ticks,
            failed,
        )

    protected fun late(long: Duration, settings: Settings = this.settings): Guidance {
        val readings = AtomicInteger()
        return Guidance(
            SPANS,
            Worktrees(SPANS, Unwatched, USER_HOME),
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
            { steady() + if (readings.incrementAndGet() > 2) long else Duration.ZERO },
            ticks,
            failed,
        )
    }

    protected fun linked(): Worktree =
        linkedTo(temporary.resolve("linked${links++}"), synced.main)

    protected fun visited(): Path {
        val there = linked().root
        hook("PostToolUse", shell("git -C $there status"))
        looked()
        hook("PostToolUse", SEARCH)
        return there
    }

    protected fun worked(): Path {
        val there = linked().root
        hook("PostToolUse", shell("cd $there && git status"))
        looked()
        hook("PostToolUse", SEARCH)
        return there
    }

    protected fun unread(vararg checkouts: Path): String {
        val (them, there) = if (checkouts.size == 1) "1 checkout" to "it" else "${checkouts.size} checkouts" to "them"
        return "entangler: $them could not be read within 1 s, so it is not known yet which source files this session's shell " +
            "commands changed in $there, nor what the analyzers find in its changes there: ${checkouts.joinToString(" ")}\n" +
            "That is read once git answers, and what is found reaches you with a later tool call. If you changed source files " +
            "there, name each to this before you finish: ${home.launcher} check <file>...\n"
    }

    protected fun unanswered(): String =
        "entangler: git could not report on 1 checkout, so it is not known which source files this session's shell commands " +
            "changed in it, nor what the analyzers find in its changes there: .\nThis is not said again until git has answered. " +
            "If you changed source files there, name each to this before you finish: ${home.launcher} check <file>...\n"

    protected fun lost(): String =
        "entangler: git could not tell which commit 1 checkout was at when this session came to it, so it is not known which " +
            "source files the commits made there between then and git's first answer changed, nor what the analyzers find in " +
            "those changes: .\nThis is not said again. If this session committed changes to source files there before now, name " +
            "each to this before you finish: ${home.launcher} check <file>...\n"

    protected fun silence() {
        val head = synced.main.resolve(".git/HEAD")
        pointed = head.readText()
        head.writeText("unreadable\n")
    }

    protected fun answer() {
        synced.main.resolve(".git/HEAD").writeText(pointed)
    }

    protected fun holding(reply: String): String? =
        parseObject(reply)!!.let { it.str("reason") ?: it.obj("hookSpecificOutput")?.str("additionalContext") }

    protected fun held(session: String = "s", harness: Harness = CLAUDE): String {
        assertThat(holding(hook("Stop", harness = harness, session = session))).isNotNull()
        return guidance.left(session).groupBy { it.relPath }.entries.joinToString("") { (path, told) ->
            "$path\n" + told.joinToString("") { it.finding.run { "  $line:$column $analyzer $rule: $message\n" } }
        }
    }

    protected fun naming(file: String, vararg findings: String): String =
        "entangler: 1 file has static-analysis findings from this session. Fix them before you finish.\n$file\n" +
            findings.joinToString("") { "  $it\n" }

    protected fun unplaced(files: Int, file: String, vararg findings: String): String =
        "entangler: static analysis cannot tell whether these findings in ${if (files == 1) "1 file" else "$files files"} this " +
            "session changed were there before it. What each file held before, read beside this session's other changes, has " +
            "them too or could not be analyzed, so each was there before or comes from a change this session made to another " +
            "file. Check them against your changes before you finish.\n$file\n" +
            findings.joinToString("") { "  $it\n" }

    protected fun shared(file: String, vararg findings: String): String =
        "entangler: 1 file changed in a checkout this session shares with another session, and static analysis cannot tell " +
            "which session changed it: no session edited it with a tool, and the shell commands of more than one session ran " +
            "there when it changed, or of none. These findings are in what changed and are counted as no session's. Check them " +
            "against your changes before you finish.\n$file\n" +
            findings.joinToString("") { "  $it\n" }

    protected fun untraced(file: String): String =
        "entangler: what $file held before this session changed it is not known, so it is not known which of the findings in it " +
            "now are from this session. This prints every finding it has for it: ${home.launcher} check $file\n"

    protected fun shell(command: String): String =
        ""","tool_name":"Bash","tool_input":{"command":"${command.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")}"}"""

    protected fun said(reply: String): String =
        parseObject(reply)!!.obj("hookSpecificOutput")!!.str("additionalContext")!!

    protected fun unsettle(content: String) {
        sync()
        marked.rebuilding = true
        synced.main.resolve(SOURCE).writeText(content)
        hook("PostToolUse", EDIT)
        settle()
    }
}
