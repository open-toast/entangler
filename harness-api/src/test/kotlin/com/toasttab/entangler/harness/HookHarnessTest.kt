package com.toasttab.entangler.harness

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import java.nio.file.Path

private const val STOP = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val ADVICE = """{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"a"}"""

private class Plain(
    tools: String?
) : HookHarness() {
    override val name = "plain"
    override val title = "Plain"
    override val setup = Setup("", "", false, listOf(Hook(Moment.AFTER_TOOL, tools, Http(1))), null, "")

    override fun written(tool: String, input: JsonObject): List<String> =
        if (tool == "Put") listOfNotNull(input.text("to")) else emptyList()
}

private val PLAIN = Plain(null)

private fun event(payload: String): Event =
    PLAIN.event(Json.parseToJsonElement(payload) as JsonObject)!!

class HookHarnessTest {
    @Test
    fun `parses the event type from either payload key`() {
        assertThat(event("""{"hook_event_name":"PreToolUse"}""").moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(event("""{"event":"UserPromptSubmit"}""").moment).isEqualTo(Moment.PROMPT)
    }

    @Test
    fun `ignores payloads without a supported event type`() {
        assertThat(PLAIN.event(Json.parseToJsonElement("""{"hook_event_name":"Notification","session_id":"s"}""") as JsonObject)).isNull()
        assertThat(PLAIN.event(JsonObject(emptyMap()))).isNull()
    }

    @Test
    fun `uses the event's session id or unknown if missing`() {
        assertThat(event(STOP).session).isEqualTo("s")
        assertThat(event("""{"event":"Stop"}""").session).isEqualTo("unknown")
    }

    @Test
    fun `only the shell tool supplies a shell command`() {
        val shell = event("""{"event":"PostToolUse","tool_name":"Bash","tool_input":{"command":"cd /repo && ls"}}""")
        val other = event("""{"event":"PostToolUse","tool_name":"Put","tool_input":{"command":"not a shell's","to":"/r/B.kt"}}""")

        assertThat(shell.command).isEqualTo("cd /repo && ls")
        assertThat(other.command).isNull()
    }

    @Test
    fun `resolves write paths relative to the session directory`() {
        val relative = event("""{"event":"PreToolUse","cwd":"/repo","tool_name":"Put","tool_input":{"to":"a/../a/B.kt"}}""")
        val absolute = event("""{"event":"PreToolUse","cwd":"/repo","tool_name":"Put","tool_input":{"to":"/else/C.kt"}}""")

        assertThat(relative.edited).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(absolute.edited).containsExactly(Path.of("/else/C.kt"))
        assertThat(relative.read).isNull()
        assertThat(relative.proposed("x")).isNull()
    }

    @Test
    fun `stop reports whether the turn was already blocked`() {
        assertThat(event(STOP).held).isFalse()
        assertThat(event("""{"event":"Stop","stop_hook_active":true}""").held).isTrue()
    }

    @Test
    fun `hook prints the block reason, advice keyed by event name, or nothing`() {
        val stop = event(STOP)

        assertThat(PLAIN.reply(stop, Answer(advice = "a", hold = "r"))).isEqualTo("""{"decision":"block","reason":"r"}""")
        assertThat(PLAIN.reply(stop, Answer(advice = "a"))).isEqualTo("$ADVICE}")
        assertThat(PLAIN.reply(stop, Answer())).isEqualTo(NOTHING)
    }

    @Test
    fun `hook output includes the notice for the user`() {
        val stop = event(STOP)

        assertThat(PLAIN.reply(stop, Answer(notice = "n"))).isEqualTo("""{"systemMessage":"n"}""")
        assertThat(PLAIN.reply(stop, Answer(advice = "a", notice = "n"))).isEqualTo("""$ADVICE,"systemMessage":"n"}""")
    }

    @Test
    fun `a post-tool hook with no tool filter reports every tool call`() {
        assertThat(PLAIN.setup.tellsEveryCall).isTrue()
        assertThat(Plain("Put").setup.tellsEveryCall).isFalse()
    }
}
