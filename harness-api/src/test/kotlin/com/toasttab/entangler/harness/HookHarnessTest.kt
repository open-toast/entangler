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

package com.toasttab.entangler.harness

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test
import java.nio.file.Path

private const val STOP = """{"hook_event_name":"Stop","session_id":"s"}"""
private const val ADVICE = """{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"a"}"""

private class Plain(
    tools: String?,
    override val holdsWithContext: Boolean = false
) : HookHarness() {
    override val name = "plain"
    override val title = "Plain"
    override val setup = Setup("", "", false, listOf(Hook(Moment.AFTER_TOOL, tools, Http(1))), null, "")

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "Bash" -> shell(input)
            "Put" -> ToolCall.Change(listOfNotNull(decode(Put.serializer(), input)?.to))
            else -> ToolCall.Other
        }
}

@Serializable
private class Put(
    val to: String? = null
)

private val PLAIN = Plain(null)

private object Filing : HookHarness() {
    override val name = "filing"
    override val title = "Filing"
    override val setup = Setup("", "", false, emptyList(), null, "")

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "Read" -> read(input)
            "Write" -> write(input)
            "Edit" -> edit(input)
            "MultiEdit" -> multiEdit(input)
            else -> ToolCall.Other
        }
}

private fun filing(tool: String, input: String): Event =
    Filing.event(HookPayload.read("""{"event":"PreToolUse","cwd":"/repo","tool_name":"$tool","tool_input":$input}""")!!)!!

private fun event(payload: String): Event =
    PLAIN.event(HookPayload.read(payload)!!)!!

class HookHarnessTest {
    @Test
    fun `parses the event type from either payload key`() {
        assertThat(event("""{"hook_event_name":"PreToolUse"}""").moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(event("""{"event":"UserPromptSubmit"}""").moment).isEqualTo(Moment.PROMPT)
    }

    @Test
    fun `ignores payloads without a supported event type`() {
        assertThat(PLAIN.event(HookPayload.read("""{"hook_event_name":"Notification","session_id":"s"}""")!!)).isNull()
        assertThat(PLAIN.event(HookPayload())).isNull()
    }

    @Test
    fun `uses the event's session or falls back to a session keyed only by harness and directory`() {
        assertThat(event(STOP).session).isEqualTo("s")
        assertThat(event("""{"event":"Stop","cwd":"/work"}""").session).isEqualTo("unnamed ${PLAIN.name} session in /work")
        assertThat(event("""{"event":"Stop","cwd":"/else"}""").session).isEqualTo("unnamed ${PLAIN.name} session in /else")
        assertThat(event("""{"event":"Stop"}""").session).isEqualTo("unnamed ${PLAIN.name} session in no directory")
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
    fun `a file tool call reports the target file and its proposed contents`() {
        val written = filing("Write", """{"file_path":"A.kt","content":"class A"}""")
        val edited = filing("Edit", """{"file_path":"A.kt","old_string":"a","new_string":"b","replace_all":true}""")
        val twice =
            filing("MultiEdit", """{"file_path":"A.kt","edits":[{"old_string":"a","new_string":"b"},{"old_string":"b a","new_string":"c"}]}""")

        assertThat(listOf(written, edited, twice).map { it.edited }.distinct()).containsExactly(listOf(Path.of("/repo/A.kt")))
        assertThat(written.proposed("class B")).isEqualTo("class A")
        assertThat(edited.proposed("a a")).isEqualTo("b b")
        assertThat(twice.proposed("a a")).isEqualTo("c")
        assertThat(edited.proposed(null)).isNull()
    }

    @Test
    fun `a file tool call without content identifies the file but proposes no changes`() {
        val written = filing("Write", """{"file_path":"A.kt"}""")
        val edited = filing("Edit", """{"file_path":"A.kt","old_string":"a"}""")
        val partly = filing("MultiEdit", """{"file_path":"A.kt","edits":[{"old_string":"a","new_string":"b"},{"old_string":"c"}]}""")

        assertThat(listOf(written, edited, partly).map { it.edited }.distinct()).containsExactly(listOf(Path.of("/repo/A.kt")))
        assertThat(listOf(written, edited, partly).map { it.proposed("a c") }.distinct()).containsExactly(null)
    }

    @Test
    fun `a file tool call without a path reads and writes nothing`() {
        val calls = listOf("Write", "Edit", "MultiEdit", "Read").map { filing(it, """{"content":"class A"}""") }

        assertThat(calls.flatMap { it.edited }).isEmpty()
        assertThat(calls.mapNotNull { it.read }).isEmpty()
        assertThat(filing("Read", """{"file_path":"A.kt"}""").read).isEqualTo(Path.of("/repo/A.kt"))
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
    fun `a harness that uses context to block a turn returns the reason as advice without a decision`() {
        val quiet = Plain(null, holdsWithContext = true)
        val ending = quiet.event(HookPayload.read("""{"hook_event_name":"SubagentStop","agent_id":"a"}""")!!)!!

        assertThat(quiet.reply(event(STOP), Answer(advice = "a", hold = "r")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"Stop","additionalContext":"r"}}""")
        assertThat(quiet.reply(ending, Answer(hold = "r")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"SubagentStop","additionalContext":"r"}}""")
        assertThat(quiet.reply(event(STOP), Answer(advice = "a"))).isEqualTo("$ADVICE}")
        assertThat(quiet.reply(event(STOP), Answer())).isEqualTo(NOTHING)
    }

    @Test
    fun `tool and stop events identify the subagent and omit its id for the main agent`() {
        val call = event("""{"event":"PostToolUse","session_id":"s","agent_id":"a","agent_type":"general-purpose","tool_name":"Put"}""")
        val ending = event("""{"hook_event_name":"SubagentStop","session_id":"s","agent_id":"a","stop_hook_active":true}""")

        assertThat(call.agent).isEqualTo("a")
        assertThat(call.session).isEqualTo("s")
        assertThat(ending.moment).isEqualTo(Moment.SUBAGENT_STOP)
        assertThat(ending.agent).isEqualTo("a")
        assertThat(ending.held).isTrue()
        assertThat(event(STOP).agent).isNull()
    }

    @Test
    fun `reads each background task with just the fields the harness supplied`() {
        val tasks = """[{"id":"a","type":"subagent","status":"running","started":3},{"id":"b","type":"shell"},{}]"""

        val read = HookPayload.read("""{"event":"Stop","background_tasks":$tasks}""")

        assertThat(read?.backgroundTasks)
            .containsExactly(BackgroundTask("a", "subagent", "running"), BackgroundTask(id = "b", type = "shell"), BackgroundTask())
            .inOrder()
    }

    @Test
    fun `stop identifies running subagents when the harness lists background tasks`() {
        val tasks =
            """[{"id":"a","type":"subagent","status":"running"},{"id":"b","type":"subagent","status":"completed"},
                {"id":"c","type":"shell","status":"running"},{"id":"d","type":"subagent"}]"""

        assertThat(event("""{"event":"Stop","background_tasks":$tasks}""").running).containsExactly("a", "d")
        assertThat(event("""{"event":"Stop","background_tasks":$tasks}""").listed)
            .containsExactly("subagent:running:a", "subagent:completed:b", "shell:running:c", "subagent:null:d")
            .inOrder()
        assertThat(event("""{"event":"Stop","background_tasks":[]}""").running).isEmpty()
        assertThat(event(STOP).running).isNull()
    }

    @Test
    fun `hook output includes the notice for the user`() {
        val stop = event(STOP)

        assertThat(PLAIN.reply(stop, Answer(notice = "n"))).isEqualTo("""{"systemMessage":"n"}""")
        assertThat(PLAIN.reply(stop, Answer(advice = "a", notice = "n"))).isEqualTo("""$ADVICE,"systemMessage":"n"}""")
    }

    @Test
    fun `a post-tool hook with no tool filter reports every tool call`() {
        assertThat(Plain(null).setup.tellsEveryCall).isTrue()
        assertThat(Plain("Put").setup.tellsEveryCall).isFalse()
        assertThat(Setup("", "", false, listOf(Hook(Moment.BEFORE_TOOL, null, Http(1))), null, "").tellsEveryCall).isFalse()
        assertThat(Setup("", "", false, emptyList(), null, "").tellsEveryCall).isFalse()
    }

    @Test
    fun `agent receives hook output before tool calls unless the harness opts out`() {
        assertThat(Plain(null).hearsBeforeTools).isTrue()
    }

    @Test
    fun `events have no mark unless the harness supplies one`() {
        assertThat(event(STOP).mark).isNull()
    }

    @Test
    fun `calls without a known file write propose no content`() {
        val shell = event("""{"event":"PreToolUse","tool_name":"Bash","tool_input":{"command":"ls"}}""")
        val changed = event("""{"event":"PreToolUse","tool_name":"Put","tool_input":{"to":"/r/B.kt"}}""")
        val unknown = event("""{"event":"PreToolUse","tool_name":"Search","tool_input":{}}""")
        val read = filing("Read", """{"file_path":"A.kt"}""")

        assertThat(listOf(shell, changed, unknown, read).map { it.proposed("class A") }).containsExactly(null, null, null, null)
    }

    @Test
    fun `keeps the raw payload but prints only known fields`() {
        val text = """{"hook_event_name":"Stop","session_id":"s","stop_hook_active":true}"""
        val payload = HookPayload.read("""{"hook_event_name":"Stop","session_id":"s","stop_hook_active":true,"turn":7}""")!!

        assertThat(payload.raw!!.keys).containsExactly("hook_event_name", "session_id", "stop_hook_active", "turn")
        assertThat(payload.print()).isEqualTo(text)
    }

    @Test
    fun `a harness can name its shell tool and override the working directory from tool input`() {
        val custom =
            object : HookHarness() {
                override val name = "custom"
                override val title = "Custom"
                override val setup = Setup("", "", false, emptyList(), null, "")

                override fun call(tool: String, input: JsonObject): ToolCall =
                    decode(Exec.serializer(), input)?.takeIf { tool == "exec" }?.let { ToolCall.Shell(it.command, it.workdir) } ?: ToolCall.Other
            }
        val payload =
            HookPayload.read("""{"event":"PreToolUse","cwd":"/session","tool_name":"exec","tool_input":{"command":"ls","workdir":"/other"}}""")!!

        val event = custom.event(payload)!!

        assertThat(event.command).isEqualTo("ls")
        assertThat(event.cwd).isEqualTo(Path.of("/other"))
    }

    @Test
    fun `rejects payloads with mistyped fields but treats malformed tool input as a call with no edits`() {
        val odd = event("""{"event":"PreToolUse","cwd":"/repo","tool_name":"Put","tool_input":{"to":["a"]}}""")
        val bare = event("""{"event":"PreToolUse","cwd":"/repo","tool_name":"Put","tool_input":"text"}""")

        assertThat(HookPayload.read("""{"event":"Stop","session_id":{"id":"s"}}""")).isNull()
        assertThat(HookPayload.read("""{"event":"Stop","background_tasks":"none"}""")).isNull()
        assertThat(HookPayload.read("not json")).isNull()
        assertThat(odd.edited).isEmpty()
        assertThat(bare.edited).isEmpty()
        assertThat(bare.tool).isEqualTo("Put")
    }

    @Test
    fun `uses the default value for a null field`() {
        val stop = event("""{"event":"Stop","stop_hook_active":null,"agent_id":null,"background_tasks":null}""")

        assertThat(stop.held).isFalse()
        assertThat(stop.agent).isNull()
        assertThat(stop.running).isNull()
    }
}

@Serializable
private class Exec(
    val command: String? = null,
    val workdir: String? = null
)
