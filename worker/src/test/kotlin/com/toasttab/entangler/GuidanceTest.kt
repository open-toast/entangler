package com.toasttab.entangler

import com.github.benmanes.caffeine.cache.Ticker
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.cli.Report
import com.toasttab.entangler.engine.Analyzer
import com.toasttab.entangler.engine.Baselines
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.Host
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.Plan
import com.toasttab.entangler.engine.Pool
import com.toasttab.entangler.engine.RepoChecks
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.Shadows
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.engine.UNFORMATTED
import com.toasttab.entangler.engine.Verdict
import com.toasttab.entangler.engine.timed
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.harness.Replies
import com.toasttab.entangler.session.EventLog
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.session.Sessions
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Toolchain
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

private const val SOURCE = "app/src/A.kt"
private const val BEFORE = "class A {\n    val old = name!!\n}\n"
private const val AFTER = "class A {\n    val old = name!!\n    val new = other!!\n}\n"
private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle", "tasks": {"detekt": ["detekt"]}}"""
private const val APP_PROJECT = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "tasks": {"detekt": ["detekt"]}}"""
private const val EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$SOURCE","old_string":"a","new_string":"b"}"""
private const val SPACED = "app/src/Two Words.kt"
private const val SPACED_EDIT = ""","tool_name":"Edit","tool_input":{"file_path":"$SPACED","old_string":"a","new_string":"b"}"""

private class Marked(
    private val wirings: Wirings
) : Analyzer {
    override val id = "detekt"

    override fun plan(target: Target): Plan =
        if (wirings.of(target.worktree).models.isEmpty()) {
            Plan.NotApplicable
        } else {
            Plan.Run("marked", null, null) {
                timed {
                    Verdict(
                        Outcome.OK,
                        target.content.lines().mapIndexedNotNull { index, line ->
                            when {
                                "!!" in line -> Finding("detekt", "Marked", "asserts a value is not null", index + 1, 1)
                                line.endsWith(" ") -> Finding("detekt", UNFORMATTED, "ends in a space", index + 1, 1)
                                else -> null
                            }
                        }
                    )
                }
            }
        }
}

class GuidanceTest {
    private val synced = SyncedRepository()
    private val home = synced.home
    private val go = synced.base.resolve("go")
    private val wirings = synced.wirings()
    private val disk = Disk(0)
    private val settings = Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "10000"))
    private val metrics = Metrics(home.metrics, 1, System::currentTimeMillis) { _, _ -> }
    private val scheduler =
        Scheduler(
            analyzers = listOf(Marked(wirings)),
            cache = ResultCache(null, 100) { _, _ -> },
            buildStamp = "",
            pool = Pool("analysis", 2) { _, _ -> },
            metrics = metrics,
            history = SessionHistory(60_000, System::currentTimeMillis),
            onError = { _, _ -> },
        )
    private val host =
        Host(
            home,
            settings,
            Toolchain(home) {},
            wirings,
            ModuleModels(0, Runnable::run, wirings::of),
            Baselines(home.scratch, disk),
            Shadows(home.scratch, disk),
            disk
        ) {
        }
    private val events = EventLog(home.logs)
    private val guidance =
        Guidance(
            Worktrees(),
            wirings,
            scheduler,
            RepoChecks(host, Pool("repo-check", 1) { _, _ -> }),
            Sessions(TimeUnit.HOURS.toMillis(1), Ticker.systemTicker()),
            events,
            settings,
            metrics,
            home.launcher,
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

    private fun hook(name: String, more: String = ""): String =
        guidance.handle(HookEvent.parse("claude", parseObject("""{"hook_event_name":"$name","session_id":"s","cwd":"${synced.main}"$more}""")!!))

    private fun letSync() {
        go.writeText("")
        await { wirings.of(synced.worktree).models.isNotEmpty() }
    }

    @Test
    fun `checks pre-sync edits against the original content once the checkout syncs`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(Replies.NONE)
        assertThat(go.exists()).isFalse()
        letSync()
        val stopped = parseObject(hook("Stop"))!!

        assertThat(stopped.str("decision")).isEqualTo("block")
        assertThat(stopped.str("reason")).contains(SOURCE)
        assertThat(stopped.str("reason")).contains("3:1 detekt Marked")
        assertThat(stopped.str("reason")).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `lists covered Gradle tasks once at session start in a synced checkout`() {
        go.writeText("")
        wirings.sync(synced.worktree)

        val started = parseObject(hook("SessionStart"))!!.obj("hookSpecificOutput")!!.str("additionalContext")

        assertThat(started).contains("The analyzers behind the Gradle tasks detekt check each source file you change")
        assertThat(hook("UserPromptSubmit")).isEqualTo(Replies.NONE)
    }

    @Test
    fun `shows guidance at the first prompt after sync if the session started before sync`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("SessionStart")).isEqualTo(Replies.NONE)
        assertThat(hook("UserPromptSubmit")).isEqualTo(Replies.NONE)
        hook("PostToolUse", EDIT)
        letSync()
        val prompted = parseObject(hook("UserPromptSubmit"))!!.obj("hookSpecificOutput")!!.str("additionalContext")

        assertThat(prompted).contains("The analyzers behind the Gradle tasks detekt check each source file you change")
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
            "findings told to the agent: 1, withheld for compile errors: 0",
            "1 detekt Marked",
            "turn ends 1, blocked 1, findings fixed before the turn ended 0, still present 1",
        )
    }

    @Test
    fun `quotes a path with spaces as one argument in the format command`() {
        go.writeText("")
        wirings.sync(synced.worktree)
        synced.main.resolve(SPACED).writeText("class TwoWords \n")

        hook("PostToolUse", SPACED_EDIT)
        val reason = parseObject(hook("Stop"))!!.str("reason")

        assertThat(reason).contains("To format: ${home.launcher} format '${synced.main.resolve(SPACED)}'\n")
    }

    @Test
    fun `sends no guidance and records nothing when the mode is off`() {
        go.writeText("")
        wirings.sync(synced.worktree)
        synced.main.resolve(SOURCE).writeText(AFTER)
        settings.mode("off")

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(Replies.NONE)
        assertThat(hook("Stop")).isEqualTo(Replies.NONE)
        assertThat(events.file.exists()).isFalse()
    }
}
