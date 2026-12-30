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

package com.toasttab.entangler.regression

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.opencode.OpenCode
import com.toasttab.entangler.harness.pi.Pi
import com.toasttab.entangler.log.LoggedEvent
import com.toasttab.entangler.log.ToldFinding
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val PASSING =
    """
    app/src/main/kotlin/com/example/todo/EntanglerRegression.kt
      lint       OK        81.3 ms
      detekt-tr  OK        40.0 ms
      detekt     OK        cached
      spotless   OK        2.0 ms
    """.trimIndent() + "\n"
private const val HOOKS =
    """{"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "~/.entangler/bin/entangle hook claude", "timeout": 15}]}]}}"""
private val TOLD = listOf(ToldFinding(rule = "NewApi"))

private fun heard(session: String, harness: String, at: Long = 0): LoggedEvent =
    LoggedEvent(at = at, session = session, harness = harness, event = "PostToolUse", tool = "Bash")

private class Paused : Clock() {
    val pauses = mutableListOf<Duration>()
    private var now = Instant.EPOCH

    fun pause(time: Duration) {
        pauses += time
        now += time
    }

    override fun instant(): Instant =
        now

    override fun getZone(): ZoneId =
        ZoneOffset.UTC

    override fun withZone(zone: ZoneId): Clock =
        this
}

class CommandsTest {
    @TempDir
    lateinit var temporary: Path

    private lateinit var stage: Stage

    private val scratch
        get() = stage.worktree.resolve(Scratch.RELATIVE)

    @BeforeEach
    fun stage() {
        stage = Stage(temporary)
    }

    @AfterEach
    fun close() {
        stage.close()
    }

    private fun agent(printed: String): Path {
        val agent = temporary.resolve("agent")
        agent.writeText(
            "#!/bin/sh\nenv > \"$0.environment\"\nprintf '%s\\n' \"$@\" > \"$0.words\"\n${written(Scratch.CLEAN)}\necho '$printed'\n"
        )
        agent.toFile().setExecutable(true)
        return agent
    }

    private fun given(agent: Path): Map<String, String> =
        agent.resolveSibling("agent.environment").readLines().filter {
            '=' in it
        }.associate { it.substringBefore('=') to it.substringAfter('=') }

    private fun words(agent: Path): List<String> =
        agent.resolveSibling("agent.words").readLines()

    private fun session(vararg arguments: String, clock: InstantSource = InstantSource.system()) =
        AgentSession({ stage.site }, clock).test(arguments.toList())

    @Test
    fun `agent session passes when the worker sees the shell commands and all analyzers pass the final file`() {
        val agent = agent("""{"type":"system","session_id":"session-1"}""")
        val transcript = temporary.resolve("transcript.jsonl")
        stage.says("check", PASSING)
        stage.logged(heard("session-1", "claude"))

        val result = session("--command", agent.toString(), "--transcript", transcript.toString())

        val worktree = stage.worktree.toRealPath()
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(stage.asked())
            .containsExactly("sync ${stage.worktree}", "start", "mode", "check ${worktree.resolve(Scratch.RELATIVE)}")
            .inOrder()
        assertThat(given(agent)["PWD"]).isEqualTo(worktree.toString())
        assertThat(words(agent).first()).isEqualTo("-p")
        assertThat(transcript.readText()).isEqualTo("""{"type":"system","session_id":"session-1"}""" + "\n")
        assertThat(scratch.exists()).isFalse()
    }

    @Test
    fun `agent session fails when any analyzer finds a problem in the final file`() {
        val agent = agent("""{"type":"system","session_id":"session-1"}""")
        stage.says("check", PASSING + "    3:7 UndocumentedPublicClass: Missing.\n")
        stage.logged(heard("session-1", "claude"))

        val result = session("--command", agent.toString())

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(scratch.exists()).isFalse()
    }

    @Test
    fun `without a session id uses the last session logged for that harness since the agent started`() {
        val agent = agent("The file passes static analysis.")
        stage.says("check", PASSING)
        stage.logged(LoggedEvent(at = 5, session = "earlier", harness = "devin", event = "Stop"), heard("later", "devin", at = 20))

        val since = session("--harness", "devin", "--command", agent.toString(), clock = InstantSource.fixed(Instant.ofEpochMilli(10)))
        val after = session("--harness", "devin", "--command", agent.toString(), clock = InstantSource.fixed(Instant.ofEpochMilli(30)))

        assertThat(since.statusCode).isEqualTo(0)
        assertThat(after.statusCode).isEqualTo(1)
    }

    @Test
    fun `rejects unsupported scripted harnesses before starting the agent`() {
        val agent = agent("")

        val result = session("--harness", "codex", "--scripted", "llmposter", "--command", agent.toString())

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).isEqualTo("--scripted answers Claude Code, pi and OpenCode only\n")
        assertThat(agent.resolveSibling("agent.words").exists()).isFalse()
    }

    @Test
    fun `rejects scripted Claude Code sessions when the user home has no entangler hooks`() {
        val settings = stage.claude.resolve("settings.json")

        val missing = session("--scripted", "llmposter")
        settings.writeText("""{"hooks": {"Stop": [{"hooks": [{"type": "command", "command": "their-own-bell"}]}]}}""")
        val theirs = session("--scripted", "llmposter")

        assertThat(listOf(missing.statusCode, theirs.statusCode)).containsExactly(1, 1)
        assertThat(missing.stderr).isEqualTo("$settings has no entangler hooks: run bin/entangle install claude first\n")
        assertThat(theirs.stderr).isEqualTo(missing.stderr)
    }

    @Test
    fun `scripted Claude Code uses an isolated home, hooks pointing to this installation and the requested model`() {
        val agent = agent("""{"type":"system","session_id":"session-1"}""")
        stage.claude.resolve("settings.json").writeText(HOOKS)
        stage.says("check", PASSING)
        stage.logged(heard("session-1", "claude").copy(told = TOLD))

        val result = session("--scripted", modelStandIn(temporary).toString(), "--command", agent.toString())

        val scripted = stage.installation.home.resolve("var/regression-scripted")
        val given = given(agent)
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(given["CLAUDE_CONFIG_DIR"]).isEqualTo(scripted.resolve("home").toString())
        assertThat(given["ANTHROPIC_BASE_URL"]).matches("http://127\\.0\\.0\\.1:\\d+")
        assertThat(scripted.resolve("home/settings.json").readText()).contains("\"command\":\"${stage.installation.launcher} hook claude\"")
        assertThat(scripted.resolve("fixtures.yaml").readText()).isEqualTo(script(CLAUDE_SHELL, described = true).text())
        assertThat(words(agent)).containsAtLeast("--model", "haiku").inOrder()
    }

    @Test
    fun `scripted session fails if it receives no findings`() {
        val agent = agent("""{"type":"system","session_id":"session-1"}""")
        stage.claude.resolve("settings.json").writeText(HOOKS)
        stage.says("check", PASSING)
        stage.logged(heard("session-1", "claude"))

        val result = session("--scripted", modelStandIn(temporary).toString(), "--command", agent.toString())

        assertThat(result.statusCode).isEqualTo(1)
    }

    @Test
    fun `scripted pi uses an isolated home with the extension and the model the script serves`() {
        val agent = agent("""{"type":"session","version":3,"id":"p1"}""")
        stage.says("check", PASSING)
        stage.logged(heard("p1", "pi").copy(told = TOLD))

        val result = session("--harness", "pi", "--scripted", modelStandIn(temporary).toString(), "--command", agent.toString())

        val scripted = stage.installation.home.resolve("var/regression-scripted-pi")
        val home = scripted.resolve("home")
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(given(agent)).containsAtLeast("HOME", home.toString(), "PI_OFFLINE", "1")
        assertThat(home.resolve(".pi/agent/extensions/entangler.ts").readText()).isEqualTo(Pi().setup.content)
        assertThat(home.resolve(".pi/agent/models.json").readText()).containsMatch("\"baseUrl\":\"http://127\\.0\\.0\\.1:\\d+\"")
        assertThat(home.resolve(".entangler/bin/entangle").readText()).contains(stage.installation.launcher.toString())
        assertThat(scripted.resolve("fixtures.yaml").readText()).isEqualTo(script(PI_SHELL, described = false).text())
        assertThat(words(agent).takeLast(2)).containsExactly("--model", PI_MODEL).inOrder()
    }

    @Test
    fun `scripted OpenCode uses an isolated home with the plugin and the requested model`() {
        val agent = agent("""{"type":"step_start","sessionID":"o1"}""")
        stage.says("check", PASSING)
        stage.logged(heard("o1", "opencode").copy(told = TOLD))
        val model = modelStandIn(temporary).toString()

        val result = session("--harness", "opencode", "--scripted", model, "--command", agent.toString(), "--model", "scripted/other")

        val scripted = stage.installation.home.resolve("var/regression-scripted-opencode")
        val home = scripted.resolve("home")
        assertThat(result.statusCode).isEqualTo(0)
        assertThat(given(agent)).containsAtLeast("HOME", home.toString(), "OPENCODE_DISABLE_AUTOUPDATE", "1")
        assertThat(home.resolve(".config/opencode/plugins/entangler.ts").readText()).isEqualTo(OpenCode().setup.content)
        assertThat(home.resolve(".config/opencode/opencode.json").readText()).containsMatch("\"baseURL\":\"http://127\\.0\\.0\\.1:\\d+/v1\"")
        assertThat(scripted.resolve("fixtures.yaml").readText()).isEqualTo(script(OPENCODE_SHELL, described = false).text())
        assertThat(words(agent)).containsAtLeast("--model", "scripted/other").inOrder()
    }

    @Test
    fun `shell session starts in the main checkout and each command switches to the second worktree`() {
        val clock = Paused()

        val result = ShellSession({ stage.site }, clock, clock::pause).test(emptyList())

        val heard = stage.heard()
        val worktree = stage.worktree.toRealPath()
        assertThat(result.statusCode).isEqualTo(1)
        assertThat(heard.map { it.session }.distinct()).containsExactly("regression-0")
        assertThat(heard.map { it.directory }.distinct()).containsExactly(stage.main.toRealPath().toString())
        assertThat(heard.map { it.name }.take(3)).containsExactly("SessionStart", "UserPromptSubmit", "PreToolUse").inOrder()
        assertThat(heard.last().name).isEqualTo("Stop")
        assertThat(heard.mapNotNull { it.command }.filterNot { it.startsWith("cd $worktree && ") }).isEmpty()
        assertThat(stage.asked()).contains("format ${worktree.resolve(Scratch.RELATIVE)}")
    }

    @Test
    fun `shell session waits 1 s between read-only commands and removes the scratch file`() {
        val clock = Paused()

        ShellSession({ stage.site }, clock, clock::pause).test(emptyList())

        assertThat(clock.pauses.distinct()).containsExactly(Duration.ofSeconds(1))
        assertThat(clock.pauses).hasSize(4 + 60 + 60 + 30)
        assertThat(stage.changed()).isEmpty()
        assertThat(stage.worktree.resolve(Scratch.LAYOUT_RELATIVE).exists()).isFalse()
    }

    @Test
    fun `extension restarts the worker to compare SessionStart responses with and without the extension`() {
        stage.replying = { """{"hookSpecificOutput": {"additionalContext": "Skip detekt."}}""" }

        val result = Extension { stage.site }.test(emptyList())

        val worktree = stage.worktree.toRealPath()
        val checked = "check ${worktree.resolve(SCRATCH)}"
        val restarted = listOf("stop", "sync $worktree")
        assertThat(result.statusCode).isEqualTo(1)
        assertThat(stage.asked().drop(3)).isEqualTo(restarted + listOf(checked, "status") + restarted + listOf(checked, "stop"))
        assertThat(stage.heard().map { it.session }).containsExactly("extension-with", "extension-without").inOrder()
        assertThat(stage.heard().map { it.name to it.directory }.distinct()).containsExactly("SessionStart" to worktree.toString())
        assertThat(stage.changed()).isEmpty()
    }

    @Test
    fun `against-gradle runs module tasks without asking the worker for findings and restores its edits`() {
        val result = AgainstGradle { stage.site }.test(emptyList())

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(stage.asked().subList(0, 2)).containsExactly("sync ${stage.worktree}", "start").inOrder()
        assertThat(stage.asked()).doesNotContain("mode")
        assertThat(stage.built().drop(1).first()).isEqualTo("--continue --console=plain -q :app:detekt :app:detektDebug :app:lintDebug")
        assertThat(
            stage.built()
        ).containsAtLeast("--continue --console=plain -q :app:spotlessApply", "--continue --console=plain -q :app:compileReleaseKotlin")
        assertThat(stage.worktree.resolve(Scratch.MANIFEST_FILE).readText()).isEqualTo(MANIFEST)
        assertThat(stage.worktree.resolve("app/build.gradle.kts").readText()).isEqualTo(BUILD_SCRIPT)
        assertThat(stage.changed()).isEmpty()
    }
}
