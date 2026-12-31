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

package com.toasttab.entangler.harness.antigravity

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Moment
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader

private val AGY = Antigravity()
private const val COMMON = """"conversationId":"c1","rootConversationId":"c1","cwd":"/repo","workspacePaths":["/repo"],"modelName":"m""""

private fun read(fields: String): Event? =
    AGY.event(HookPayload.read("{$COMMON,$fields}")!!)

private fun tool(event: String, name: String, args: String, more: String = ""): Event =
    read(""""hookEventName":"$event","stepIdx":2,"toolCall":{"args":$args,"id":"call_1","name":"$name"}$more""")!!

class AntigravityTest {
    @Test
    fun `worker discovers the harness through its service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("agy")
    }

    @Test
    fun `reports every tool call but the agent gets no pre-call feedback`() {
        assertThat(AGY.setup.tellsEveryCall).isTrue()
        assertThat(AGY.hearsBeforeTools).isFalse()
    }

    @Test
    fun `session start reports the conversation and directory and sends feedback to the model`() {
        val start = read(""""hookEventName":"SessionStart"""")!!

        assertThat(start.moment).isEqualTo(Moment.SESSION_START)
        assertThat(start.session).isEqualTo("c1")
        assertThat(start.agent).isNull()
        assertThat(start.cwd).isEqualTo(Path.of("/repo"))
        assertThat(AGY.reply(start, Answer(advice = "a"))).isEqualTo("""{"injectSteps":[{"systemMessage":{"systemMessage":"a"}}]}""")
        assertThat(AGY.reply(start, Answer())).isEqualTo("{}")
    }

    @Test
    fun `only the first model call in a run triggers a prompt event`() {
        val first = read(""""hookEventName":"PreInvocation","initialNumSteps":1,"invocationNum":0""")
        val later = read(""""hookEventName":"PreInvocation","initialNumSteps":9,"invocationNum":4""")

        assertThat(first?.moment).isEqualTo(Moment.PROMPT)
        assertThat(AGY.reply(first!!, Answer(advice = "a"))).isEqualTo("""{"injectSteps":[{"systemMessage":{"systemMessage":"a"}}]}""")
        assertThat(later).isNull()
        assertThat(read(""""hookEventName":"PostInvocation","invocationNum":0""")).isNull()
    }

    @Test
    fun `writes propose file contents and appends report only the path`() {
        val whole = tool("PreToolUse", "write_file", """{"Content":"hello","Overwrite":true,"Path":"/repo/notes.txt"}""")
        val added = tool("PreToolUse", "write_file", """{"Content":"more","Append":true,"Path":"notes.txt"}""")

        assertThat(whole.moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(whole.tool).isEqualTo("write_file")
        assertThat(whole.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(whole.proposed("old")).isEqualTo("hello")
        assertThat(added.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(added.proposed("old")).isNull()
    }

    @Test
    fun `an edit names the file and replaces the first match`() {
        val edit = tool("PreToolUse", "edit_file", """{"Path":"/repo/notes.txt","Replacement":"goodbye","Target":"hello"}""")
        val unknown = tool("PreToolUse", "edit_file", """{"Path":"/repo/notes.txt"}""")

        assertThat(edit.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(edit.proposed("hello hello")).isEqualTo("goodbye hello")
        assertThat(edit.proposed("other")).isNull()
        assertThat(unknown.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(unknown.proposed("hello")).isNull()
    }

    @Test
    fun `recognizes only run_command as shell and read_file as a read`() {
        val shell = tool("PreToolUse", "run_command", """{"CommandLine":"./gradlew detekt","WaitMsBeforeAsync":5000,"toolSummary":"s"}""")
        val read = tool("PostToolUse", "read_file", """{"Path":"a/B.kt"}""", ""","result":"r","error":""""")
        val other = tool("PostToolUse", "search_web", """{"Query":"q"}""")

        assertThat(shell.command).isEqualTo("./gradlew detekt")
        assertThat(shell.cwd).isEqualTo(Path.of("/repo"))
        assertThat(read.read).isEqualTo(Path.of("/repo/a/B.kt"))
        assertThat(read.edited).isEmpty()
        assertThat(other.command).isNull()
        assertThat(other.read).isNull()
        assertThat(other.edited).isEmpty()
        assertThat(listOf(shell, read, other).map { it.proposed("x") }).containsExactly(null, null, null)
    }

    @Test
    fun `a call without arguments keeps the tool name and has no edits`() {
        val bare = read(""""hookEventName":"PreToolUse","toolCall":{"id":"call_1","name":"write_file"}""")!!

        assertThat(bare.tool).isEqualTo("write_file")
        assertThat(bare.edited).isEmpty()
        assertThat(bare.proposed("x")).isNull()
    }

    @Test
    fun `appends feedback to tool output and leaves it unchanged when there is no feedback`() {
        val after = tool("PostToolUse", "write_file", """{"Content":"x","Path":"/repo/A.kt"}""", ""","result":"Created file.","error":""""")
        val silent = tool("PostToolUse", "write_file", """{"Content":"x","Path":"/repo/A.kt"}""")

        assertThat(after.moment).isEqualTo(Moment.AFTER_TOOL)
        assertThat(AGY.reply(after, Answer(advice = "a"))).isEqualTo("""{"overwriteResult":"Created file.\n\na"}""")
        assertThat(AGY.reply(after, Answer())).isEqualTo("{}")
        assertThat(AGY.reply(silent, Answer(advice = "a"))).isEqualTo("""{"overwriteResult":"a"}""")
    }

    @Test
    fun `prints nothing before a tool call`() {
        val before = tool("PreToolUse", "run_command", """{"CommandLine":"ls"}""")

        assertThat(AGY.reply(before, Answer(advice = "a"))).isEqualTo("{}")
    }

    @Test
    fun `blocking a stop resumes the run with a reason and flags an active continuation`() {
        val stop =
            read(
                """"hookEventName":"Stop","continuationActive":false,"executionNum":0,"fullyIdle":true,"terminationReason":"NO_TOOL_CALL""""
            )!!
        val again =
            read(
                """"hookEventName":"Stop","continuationActive":true,"executionNum":1,"fullyIdle":true,"terminationReason":"NO_TOOL_CALL""""
            )!!

        assertThat(stop.moment).isEqualTo(Moment.STOP)
        assertThat(stop.held).isFalse()
        assertThat(again.held).isTrue()
        assertThat(AGY.reply(stop, Answer(hold = "r"))).isEqualTo("""{"decision":"continue","reason":"r"}""")
        assertThat(AGY.reply(stop, Answer())).isEqualTo("""{"decision":"stop"}""")
    }

    @Test
    fun `failed and user-cancelled runs do not trigger a blockable stop`() {
        assertThat(read(""""hookEventName":"Stop","terminationReason":"USER_CANCELED"""")).isNull()
        assertThat(read(""""hookEventName":"Stop","terminationReason":"ERROR","error":"e"""")).isNull()
        assertThat(read(""""hookEventName":"Stop"""")?.moment).isEqualTo(Moment.STOP)
    }

    @Test
    fun `subagent tool calls and stops use the parent conversation`() {
        val nested = """"conversationId":"c2","rootConversationId":"c1","cwd":"/repo""""
        val call =
            AGY.event(
                HookPayload.read(
                    """{$nested,"hookEventName":"PostToolUse","toolCall":{"args":{"Path":"A.kt","Content":"x"},"name":"write_file"}}"""
                )!!
            )!!
        val end = AGY.event(HookPayload.read("""{$nested,"hookEventName":"Stop","terminationReason":"NO_TOOL_CALL"}""")!!)!!

        assertThat(call.session).isEqualTo("c1")
        assertThat(call.agent).isEqualTo("c2")
        assertThat(end.moment).isEqualTo(Moment.SUBAGENT_STOP)
        assertThat(end.agent).isEqualTo("c2")
        assertThat(AGY.event(HookPayload.read("""{$nested,"hookEventName":"SessionStart"}""")!!)).isNull()
        assertThat(AGY.event(HookPayload.read("""{$nested,"hookEventName":"PreInvocation","invocationNum":0}""")!!)).isNull()
    }

    @Test
    fun `session uses the command directory, then the first workspace, then no directory`() {
        val first = AGY.event(HookPayload.read("""{"conversationId":"c","cwd":"","workspacePaths":["/w"],"hookEventName":"SessionStart"}""")!!)!!
        val none = AGY.event(HookPayload.read("""{"hookEventName":"SessionStart"}""")!!)!!
        val both = AGY.event(HookPayload.read("""{"cwd":"/w/sub","workspacePaths":["/w"],"hookEventName":"SessionStart"}""")!!)!!

        assertThat(first.cwd).isEqualTo(Path.of("/w"))
        assertThat(both.cwd).isEqualTo(Path.of("/w/sub"))
        assertThat(none.cwd).isNull()
        assertThat(none.session).isEqualTo("unnamed agy session in no directory")
        assertThat(both.session).isEqualTo("unnamed agy session in /w/sub")
    }

    @Test
    fun `ignores payloads with the wrong format or a mistyped field`() {
        assertThat(AGY.event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s"}""")!!)).isNull()
        assertThat(AGY.event(HookPayload.read("""{"hookEventName":"PostToolUse","toolCall":"write_file"}""")!!)).isNull()
        assertThat(AGY.event(HookPayload())).isNull()
    }
}
