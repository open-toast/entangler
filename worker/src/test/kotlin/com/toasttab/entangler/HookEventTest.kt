package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.HookEvent
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.nio.file.Path

private fun event(harness: String, payload: String): HookEvent =
    HookEvent.parse(harness, parseObject(payload)!!)

class HookEventTest {
    @Test
    fun `only shell tool calls include a command`() {
        val shell = event("codex", """{"event":"PostToolUse","tool_name":"Bash","tool_input":{"command":"cd /repo && ls"}}""")
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"x","new_string":"y"}}"""
            )

        assertThat(shell.command).isEqualTo("cd /repo && ls")
        assertThat(edit.command).isNull()
    }

    @Test
    fun `an edit replaces only the first match`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","session_id":"s","cwd":"/repo","tool_name":"Edit","tool_input":{"file_path":"a/B.kt","old_string":"x","new_string":"y"}}"""
            )

        assertThat(edit.editedFiles()).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(edit.proposedContent("x x")).isEqualTo("y x")
    }

    @Test
    fun `replace_all replaces every match`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"x","new_string":"y","replace_all":true}}"""
            )

        assertThat(edit.proposedContent("x x")).isEqualTo("y y")
    }

    @Test
    fun `proposes no edit when the text to replace is missing`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"z","new_string":"y"}}"""
            )

        assertThat(edit.proposedContent("x x")).isNull()
    }

    @Test
    fun `a write proposes its contents even if the file doesn't exist`() {
        val write =
            event("claude", """{"hook_event_name":"PreToolUse","tool_name":"Write","tool_input":{"file_path":"/r/B.kt","content":"new"}}""")

        assertThat(write.proposedContent(null)).isEqualTo("new")
    }

    @Test
    fun `applies multiple edits in order`() {
        val edits = """[{"old_string":"a","new_string":"b"},{"old_string":"b","new_string":"c"}]"""
        val multi =
            event("claude", """{"hook_event_name":"PreToolUse","tool_name":"MultiEdit","tool_input":{"file_path":"/r/B.kt","edits":$edits}}""")

        assertThat(multi.proposedContent("a")).isEqualTo("c")
    }

    @Test
    fun `lists files updated or added by a codex patch`() {
        val patch =
            "*** Begin Patch\\n*** Update File: /repo/a/B.kt\\n@@\\n-x\\n+y\\n" +
                "*** Add File: c/D.kt\\n+z\\n*** Delete File: e/F.kt\\n*** End Patch"
        val codex =
            event(
                "codex",
                """{"event":"PostToolUse","session_id":"s","cwd":"/repo","tool_name":"apply_patch","tool_input":{"command":"$patch"}}"""
            )

        assertThat(codex.name).isEqualTo("PostToolUse")
        assertThat(codex.editedFiles()).containsExactly(Path.of("/repo/a/B.kt"), Path.of("/repo/c/D.kt")).inOrder()
    }

    @Test
    fun `reads one json object without waiting for the stream to end`() {
        val stream = ByteArrayInputStream("""  {"a":"}\"{","b":{"c":1}}{"next":true}""".toByteArray())

        assertThat(readJsonObject(stream)).isEqualTo("""{"a":"}\"{","b":{"c":1}}""")
        assertThat(readJsonObject(stream)).isEqualTo("""{"next":true}""")
        assertThat(readJsonObject(stream)).isNull()
    }
}
