package com.toasttab.entangler

import com.toasttab.entangler.harness.HookEvent
import java.io.ByteArrayInputStream
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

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

        assertEquals("cd /repo && ls", shell.command)
        assertNull(edit.command)
    }

    @Test
    fun `an edit replaces only the first match`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","session_id":"s","cwd":"/repo","tool_name":"Edit","tool_input":{"file_path":"a/B.kt","old_string":"x","new_string":"y"}}"""
            )

        assertEquals(listOf(Path.of("/repo/a/B.kt")), edit.editedFiles())
        assertEquals("y x", edit.proposedContent("x x"))
    }

    @Test
    fun `replace_all replaces every match`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"x","new_string":"y","replace_all":true}}"""
            )

        assertEquals("y y", edit.proposedContent("x x"))
    }

    @Test
    fun `proposes no edit when the text to replace is missing`() {
        val edit =
            event(
                "claude",
                """{"hook_event_name":"PreToolUse","tool_name":"Edit","tool_input":{"file_path":"/r/B.kt","old_string":"z","new_string":"y"}}"""
            )

        assertNull(edit.proposedContent("x x"))
    }

    @Test
    fun `a write proposes its contents even if the file doesn't exist`() {
        val write =
            event("claude", """{"hook_event_name":"PreToolUse","tool_name":"Write","tool_input":{"file_path":"/r/B.kt","content":"new"}}""")

        assertEquals("new", write.proposedContent(null))
    }

    @Test
    fun `applies multiple edits in order`() {
        val edits = """[{"old_string":"a","new_string":"b"},{"old_string":"b","new_string":"c"}]"""
        val multi =
            event("claude", """{"hook_event_name":"PreToolUse","tool_name":"MultiEdit","tool_input":{"file_path":"/r/B.kt","edits":$edits}}""")

        assertEquals("c", multi.proposedContent("a"))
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

        assertEquals("PostToolUse", codex.name)
        assertEquals(listOf(Path.of("/repo/a/B.kt"), Path.of("/repo/c/D.kt")), codex.editedFiles())
    }

    @Test
    fun `reads one json object without waiting for the stream to end`() {
        val stream = ByteArrayInputStream("""  {"a":"}\"{","b":{"c":1}}{"next":true}""".toByteArray())

        assertEquals("""{"a":"}\"{","b":{"c":1}}""", readJsonObject(stream))
        assertEquals("""{"next":true}""", readJsonObject(stream))
        assertNull(readJsonObject(stream))
    }
}
