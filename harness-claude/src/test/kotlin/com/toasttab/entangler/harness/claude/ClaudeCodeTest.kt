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

package com.toasttab.entangler.harness.claude

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Moment
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader

private val CLAUDE = ClaudeCode()

private fun event(tool: String, input: String): Event =
    CLAUDE.event(
        HookPayload.read("""{"hook_event_name":"PreToolUse","cwd":"/repo","tool_name":"$tool","tool_input":$input}""")!!
    )!!

class ClaudeCodeTest {
    @Test
    fun `worker discovers the harness through its service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("claude")
    }

    @Test
    fun `reports every tool call`() {
        assertThat(CLAUDE.setup.tellsEveryCall).isTrue()
    }

    @Test
    fun `tags tool events with the tool call when present and leaves others untagged`() {
        fun marked(event: String, more: String): String? =
            CLAUDE.event(HookPayload.read("""{"hook_event_name":"$event","session_id":"s"$more}""")!!)!!.mark

        assertThat(marked("PreToolUse", ""","tool_name":"Edit","tool_use_id":"t"""")).isEqualTo("t")
        assertThat(marked("PostToolUse", ""","tool_name":"Edit","tool_use_id":"t"""")).isEqualTo("t")
        assertThat(marked("PostToolUse", ""","tool_name":"Edit"""")).isNull()
        assertThat(marked("PostToolUse", ""","tool_name":"Edit","tool_use_id":7""")).isNull()
        assertThat(marked("Stop", "")).isNull()
    }

    @Test
    fun `returns turn and subagent block reasons as context without a user-visible decision`() {
        val stop = CLAUDE.event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s"}""")!!)!!
        val ending =
            CLAUDE.event(
                HookPayload.read("""{"hook_event_name":"SubagentStop","session_id":"s","agent_id":"a"}""")!!
            )!!

        assertThat(CLAUDE.reply(stop, Answer(hold = "r")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"r"}}""")
        assertThat(CLAUDE.reply(ending, Answer(hold = "r")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"SubagentStop","additionalContext":"r"}}""")
    }

    @Test
    fun `receives a hook event when a subagent stops`() {
        assertThat(CLAUDE.setup.hooks.map { it.moment }).contains(Moment.SUBAGENT_STOP)
    }

    @Test
    fun `edit identifies the file and replaces only the first match`() {
        val edit = event("Edit", """{"file_path":"a/B.kt","old_string":"x","new_string":"y"}""")

        assertThat(edit.edited).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(edit.proposed("x x")).isEqualTo("y x")
    }

    @Test
    fun `replace_all replaces every match`() {
        val edit = event("Edit", """{"file_path":"/r/B.kt","old_string":"x","new_string":"y","replace_all":true}""")

        assertThat(edit.proposed("x x")).isEqualTo("y y")
    }

    @Test
    fun `edit proposes no change if the file or the text to replace is missing`() {
        val edit = event("Edit", """{"file_path":"/r/B.kt","old_string":"z","new_string":"y"}""")

        assertThat(edit.proposed("x x")).isNull()
        assertThat(edit.proposed(null)).isNull()
    }

    @Test
    fun `a write proposes its contents even if the file doesn't exist`() {
        val write = event("Write", """{"file_path":"/r/B.kt","content":"new"}""")

        assertThat(write.edited).containsExactly(Path.of("/r/B.kt"))
        assertThat(write.proposed(null)).isEqualTo("new")
    }

    @Test
    fun `applies edits in order and proposes nothing if any match fails`() {
        val multi =
            event("MultiEdit", """{"file_path":"/r/B.kt","edits":[{"old_string":"a","new_string":"b"},{"old_string":"b","new_string":"c"}]}""")

        assertThat(multi.proposed("a")).isEqualTo("c")
        assertThat(multi.proposed("z")).isNull()
    }

    @Test
    fun `read identifies the file and reports no writes`() {
        val read = event("Read", """{"file_path":"a/B.kt"}""")

        assertThat(read.read).isEqualTo(Path.of("/repo/a/B.kt"))
        assertThat(read.edited).isEmpty()
    }

    @Test
    fun `recognizes Bash as the shell tool and predicts no file edits`() {
        val shell = event("Bash", """{"command":"./gradlew detekt","file_path":"a/B.kt"}""")

        assertThat(shell.command).isEqualTo("./gradlew detekt")
        assertThat(shell.edited).isEmpty()
        assertThat(shell.read).isNull()
    }

    @Test
    fun `other tools report no tracked reads or writes`() {
        val search = event("Grep", """{"pattern":"x","file_path":"a/B.kt"}""")

        assertThat(search.read).isNull()
        assertThat(search.edited).isEmpty()
        assertThat(search.command).isNull()
        assertThat(search.proposed("x")).isNull()
    }
}
