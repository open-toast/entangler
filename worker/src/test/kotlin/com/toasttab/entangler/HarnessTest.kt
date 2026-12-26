package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.ClaudeCode
import com.toasttab.entangler.harness.Codex
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.Moment
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.nio.file.Path

private const val STOP = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val ADVICE = """{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"a"}"""

private fun event(harness: Harness, payload: String): Event =
    harness.event(parseObject(payload)!!)!!

class HarnessTest {
    @Test
    fun `only shell tool calls include a command`() {
        val shell = event(Codex, """{"event":"PostToolUse","tool_name":"Bash","tool_input":{"command":"cd /repo && ls"}}""")
        val edit =
            event(
                ClaudeCode,
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"x","new_string":"y"}}"""
            )

        assertThat(shell.command).isEqualTo("cd /repo && ls")
        assertThat(edit.command).isNull()
    }

    @Test
    fun `an edit replaces only the first match`() {
        val edit =
            event(
                ClaudeCode,
                """{"hook_event_name":"PreToolUse","session_id":"s","cwd":"/repo","tool_name":"Edit","tool_input":{"file_path":"a/B.kt","old_string":"x","new_string":"y"}}"""
            )

        assertThat(edit.edited).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(edit.proposed("x x")).isEqualTo("y x")
    }

    @Test
    fun `replace_all replaces every match`() {
        val edit =
            event(
                ClaudeCode,
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"x","new_string":"y","replace_all":true}}"""
            )

        assertThat(edit.proposed("x x")).isEqualTo("y y")
    }

    @Test
    fun `proposes no edit when the text to replace is missing`() {
        val edit =
            event(
                ClaudeCode,
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"z","new_string":"y"}}"""
            )

        assertThat(edit.proposed("x x")).isNull()
    }

    @Test
    fun `a write proposes its contents even if the file doesn't exist`() {
        val write =
            event(ClaudeCode, """{"hook_event_name":"PreToolUse","tool_name":"Write","tool_input":{"file_path":"/r/B.kt","content":"new"}}""")

        assertThat(write.proposed(null)).isEqualTo("new")
    }

    @Test
    fun `applies multiple edits in order`() {
        val edits = """[{"old_string":"a","new_string":"b"},{"old_string":"b","new_string":"c"}]"""
        val multi =
            event(ClaudeCode, """{"hook_event_name":"PreToolUse","tool_name":"MultiEdit","tool_input":{"file_path":"/r/B.kt","edits":$edits}}""")

        assertThat(multi.proposed("a")).isEqualTo("c")
    }

    @Test
    fun `resolves read paths relative to the session directory`() {
        val read =
            event(ClaudeCode, """{"hook_event_name":"PostToolUse","cwd":"/repo","tool_name":"Read","tool_input":{"file_path":"a/B.kt"}}""")

        assertThat(read.read).isEqualTo(Path.of("/repo/a/B.kt"))
        assertThat(read.edited).isEmpty()
    }

    @Test
    fun `lists files updated or added by a codex patch`() {
        val patch =
            "*** Begin Patch\\n*** Update File: /repo/a/B.kt\\n@@\\n-x\\n+y\\n" +
                "*** Add File: c/D.kt\\n+z\\n*** Delete File: e/F.kt\\n*** End Patch"
        val codex =
            event(
                Codex,
                """{"event":"PostToolUse","session_id":"s","cwd":"/repo","tool_name":"apply_patch","tool_input":{"command":"$patch"}}"""
            )

        assertThat(codex.moment).isEqualTo(Moment.AFTER_TOOL)
        assertThat(codex.command).isNull()
        assertThat(codex.edited).containsExactly(Path.of("/repo/a/B.kt"), Path.of("/repo/c/D.kt")).inOrder()
    }

    @Test
    fun `ignores payloads without a supported event type`() {
        assertThat(ClaudeCode.event(parseObject("""{"hook_event_name":"Notification","session_id":"s"}""")!!)).isNull()
        assertThat(Codex.event(parseObject("{}")!!)).isNull()
    }

    @Test
    fun `stop reports whether the turn was already blocked`() {
        assertThat(event(ClaudeCode, STOP).held).isFalse()
        assertThat(event(Codex, """{"event":"Stop","stop_hook_active":true}""").held).isTrue()
    }

    @Test
    fun `hook prints the block reason, advice keyed by event name, or nothing`() {
        val stop = event(ClaudeCode, STOP)

        assertThat(ClaudeCode.reply(stop, Answer(advice = "a", hold = "r"))).isEqualTo("""{"decision":"block","reason":"r"}""")
        assertThat(ClaudeCode.reply(stop, Answer(advice = "a"))).isEqualTo("$ADVICE}")
        assertThat(ClaudeCode.reply(stop, Answer())).isEqualTo("{}")
    }

    @Test
    fun `hook output includes the notice for the user`() {
        val stop = event(Codex, STOP)

        assertThat(Codex.reply(stop, Answer(notice = "n"))).isEqualTo("""{"systemMessage":"n"}""")
        assertThat(Codex.reply(stop, Answer(advice = "a", notice = "n"))).isEqualTo("""$ADVICE,"systemMessage":"n"}""")
    }

    @Test
    fun `a post-tool hook with no tool filter reports every tool call`() {
        assertThat(ClaudeCode.setup.tellsEveryCall).isTrue()
        assertThat(Codex.setup.tellsEveryCall).isFalse()
    }

    @Test
    fun `reads one json object without waiting for the stream to end`() {
        val stream = ByteArrayInputStream("""  {"a":"}\"{","b":{"c":1}}{"next":true}""".toByteArray())

        assertThat(readJsonObject(stream)).isEqualTo("""{"a":"}\"{","b":{"c":1}}""")
        assertThat(readJsonObject(stream)).isEqualTo("""{"next":true}""")
        assertThat(readJsonObject(stream)).isNull()
    }
}
