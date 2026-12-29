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

package com.toasttab.entangler.harness.pi

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Layout
import com.toasttab.entangler.harness.Moment
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader

private val PI = Pi()
private const val SESSION = "01a2c325-c195-70ed-bc56-2011dab3e79c"

private fun sent(event: String, more: String = ""): Event? =
    PI.event(HookPayload.read("""{"hook_event_name":"$event","session_id":"$SESSION","cwd":"/repo"$more}""")!!)

private fun called(event: String, tool: String, id: String, input: String): Event =
    sent(event, ""","tool_name":"$tool","tool_input":$input,"tool_use_id":"$id"""")!!

private const val WRITE = """{"content":"one\ntwo\n","path":"notes.txt"}"""
private const val EDIT = """{"edits":[{"newText":"uno","oldText":"one"},{"newText":"dos","oldText":"two"}],"path":"notes.txt"}"""
private const val BASH = """{"command":"wc -l notes.txt"}"""
private const val READ = """{"path":"notes.txt"}"""

class PiTest {
    @Test
    fun `worker discovers the harness through its service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("pi")
    }

    @Test
    fun `reports every tool call but the agent gets no pre-call feedback`() {
        assertThat(PI.setup.tellsEveryCall).isTrue()
        assertThat(PI.hearsBeforeTools).isFalse()
    }

    @Test
    fun `installs the full extension with an entangler marker on the first line`() {
        val extension = PI.setup.content!!

        assertThat(PI.setup.layout).isEqualTo(Layout.WHOLE)
        assertThat(PI.setup.file).isEqualTo("extensions/entangler.ts")
        assertThat(extension.lineSequence().first()).startsWith("// Written by entangler's install command")
        assertThat(extension).contains("""join(homedir(), ".entangler", "bin", "entangle")""")
        assertThat(extension).contains("""spawn(LAUNCHER, ["hook", "${PI.name}"]""")
    }

    @Test
    fun `extension handles every configured event, uses the configured timeout and reports tools before use`() {
        val extension = PI.setup.content!!

        PI.setup.hooks.forEach { hook ->
            assertThat(extension).contains("\"${hook.event}\",\n")
            assertThat(extension).contains("  ${hook.event}: ${hook.handler.timeout},\n")
            assertThat(extension).contains("\"${hook.moment.label}\"")
            assertThat(hook.handler).isInstanceOf(Command::class.java)
        }
        val before = PI.setup.hooks.single { it.moment == Moment.BEFORE_TOOL }.matcher!!.split('|')
        assertThat(extension).contains(before.joinToString(", ", "const BEFORE = [", "];") { "\"$it\"" })
    }

    @Test
    fun `start, prompt and stop events carry the session id and directory`() {
        val events = listOf("SessionStart", "UserPromptSubmit", "Stop").map { sent(it)!! }

        assertThat(events.map { it.moment }).containsExactly(Moment.SESSION_START, Moment.PROMPT, Moment.STOP).inOrder()
        events.forEach {
            assertThat(it.session).isEqualTo(SESSION)
            assertThat(it.cwd).isEqualTo(Path.of("/repo"))
            assertThat(it.agent).isNull()
            assertThat(it.mark).isNull()
        }
    }

    @Test
    fun `marks a stop as held if the extension already continued it`() {
        assertThat(sent("Stop")!!.held).isFalse()
        assertThat(sent("Stop", ""","stop_hook_active":true""")!!.held).isTrue()
    }

    @Test
    fun `recognizes bash as the shell tool`() {
        val bash = called("PreToolUse", "bash", "toolu_llmposter_6", BASH)

        assertThat(bash.moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(bash.tool).isEqualTo("bash")
        assertThat(bash.command).isEqualTo("wc -l notes.txt")
        assertThat(bash.edited).isEmpty()
    }

    @Test
    fun `resolves read paths relative to the session directory`() {
        val read = called("PostToolUse", "read", "toolu_llmposter_8", READ)

        assertThat(read.moment).isEqualTo(Moment.AFTER_TOOL)
        assertThat(read.read).isEqualTo(Path.of("/repo/notes.txt"))
        assertThat(read.edited).isEmpty()
    }

    @Test
    fun `a write proposes its contents even if the file doesn't exist`() {
        val write = called("PreToolUse", "write", "toolu_llmposter_2", WRITE)

        assertThat(write.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(write.proposed(null)).isEqualTo("one\ntwo\n")
    }

    @Test
    fun `applies all replacements or proposes no edit if any text is missing`() {
        val edit = called("PreToolUse", "edit", "toolu_llmposter_4", EDIT)

        assertThat(edit.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(edit.proposed("one\ntwo\n")).isEqualTo("uno\ndos\n")
        assertThat(edit.proposed("one\n")).isNull()
        assertThat(edit.proposed(null)).isNull()
    }

    @Test
    fun `reports an unknown change for a write without content or an edit without a complete replacement`() {
        val changes =
            listOf(
                called("PreToolUse", "write", "w", """{"path":"/r/A.kt"}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt"}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt","edits":[]}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt","edits":[{"oldText":"a","newText":"b"},{"oldText":"c"}]}"""),
            )

        changes.forEach {
            assertThat(it.edited).containsExactly(Path.of("/r/A.kt"))
            assertThat(it.proposed("a c")).isNull()
        }
    }

    @Test
    fun `reports no reads or writes for missing paths, malformed input or unknown tools`() {
        val calls =
            listOf(
                called("PostToolUse", "read", "r", """{"offset":3}"""),
                called("PostToolUse", "write", "w", """{"content":"x"}"""),
                called("PostToolUse", "edit", "e", """{"edits":[{"oldText":"a","newText":"b"}]}"""),
                called("PostToolUse", "write", "w", """{"path":7}"""),
                called("PostToolUse", "edit", "e", """{"path":"A.kt","edits":"none"}"""),
                called("PostToolUse", "grep", "g", """{"path":"A.kt","command":"x"}"""),
            )

        calls.forEach {
            assertThat(it.edited).isEmpty()
            assertThat(it.read).isNull()
            assertThat(it.command).isNull()
        }
    }

    @Test
    fun `keeps pi's tool call id before and after execution`() {
        assertThat(called("PreToolUse", "write", "toolu_llmposter_2", WRITE).mark).isEqualTo("toolu_llmposter_2")
        assertThat(called("PostToolUse", "write", "toolu_llmposter_2", WRITE).mark).isEqualTo("toolu_llmposter_2")
        assertThat(sent("PostToolUse", ""","tool_name":"write","tool_input":$WRITE""")!!.mark).isNull()
        assertThat(sent("PostToolUse", ""","tool_name":"write","tool_use_id":7""")!!.mark).isNull()
    }

    @Test
    fun `ignores events the extension never sends`() {
        assertThat(sent("agent_settled")).isNull()
    }

    @Test
    fun `returns worker feedback as model context and blocks a held stop with the reason`() {
        val after = called("PostToolUse", "write", "toolu_llmposter_2", WRITE)

        assertThat(PI.reply(after, Answer(advice = "a")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"a"}}""")
        assertThat(PI.reply(sent("Stop")!!, Answer(hold = "r"))).isEqualTo("""{"decision":"block","reason":"r"}""")
        assertThat(PI.reply(sent("Stop")!!, Answer())).isEqualTo("{}")
    }
}
