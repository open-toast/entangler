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

package com.toasttab.entangler.harness.opencode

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

private val OPENCODE = OpenCode()
private const val SESSION = "ses_d3c8aa1f2ffe5pDHQUNdvzezZj"
private const val CHILD = "ses_d3c8a9fe1ffeS3BUlpuqg3c0O0"

private fun sent(event: String, more: String = ""): Event? =
    OPENCODE.event(HookPayload.read("""{"hook_event_name":"$event"$more,"session_id":"$SESSION","cwd":"/repo"}""")!!)

private fun called(event: String, tool: String, id: String, input: String, more: String = ""): Event =
    sent(event, ""","tool_name":"$tool","tool_input":$input,"tool_use_id":"$id"$more""")!!

private const val WRITE = """{"content":"one\ntwo\n","path":"notes.txt"}"""
private const val EDIT = """{"newString":"uno","oldString":"one","path":"notes.txt"}"""
private const val SHELL = """{"command":"wc -l notes.txt"}"""
private const val READ = """{"path":"notes.txt"}"""
private const val SUBAGENT = """{"agent":"general","description":"List the files","prompt":"List the files here."}"""
private const val IN_CHILD = ""","agent_id":"$CHILD""""

class OpenCodeTest {
    @Test
    fun `worker discovers the harness through its service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("opencode")
    }

    @Test
    fun `reports every tool call but the agent gets no pre-call feedback`() {
        assertThat(OPENCODE.setup.tellsEveryCall).isTrue()
        assertThat(OPENCODE.hearsBeforeTools).isFalse()
        assertThat(OPENCODE.setup.given).isEmpty()
    }

    @Test
    fun `installs the full plugin with an entangler marker on the first line`() {
        val plugin = OPENCODE.setup.content!!

        assertThat(OPENCODE.setup.layout).isEqualTo(Layout.WHOLE)
        assertThat(OPENCODE.setup.directory).isEqualTo(".config/opencode")
        assertThat(OPENCODE.setup.file).isEqualTo("plugins/entangler.ts")
        assertThat(plugin.lineSequence().first()).startsWith("// Written by entangler's install command")
        assertThat(plugin).contains("""join(homedir(), ".entangler", "bin", "entangle")""")
        assertThat(plugin).contains("""spawn(LAUNCHER, ["hook", "${OPENCODE.name}"]""")
    }

    @Test
    fun `plugin handles every configured hook, uses the configured timeout and reports tools before use`() {
        val plugin = OPENCODE.setup.content!!

        OPENCODE.setup.hooks.forEach { hook ->
            assertThat(plugin).contains("\"${hook.event}\",\n")
            assertThat(plugin).containsMatch("""\n  "?${Regex.escape(hook.event)}"?: ${hook.handler.timeout},\n""")
            assertThat(plugin).contains("\"${hook.moment.label}\"")
            assertThat(hook.handler).isInstanceOf(Command::class.java)
        }
        val before = OPENCODE.setup.hooks.single { it.moment == Moment.BEFORE_TOOL }.matcher!!.split('|')
        assertThat(plugin).contains(before.joinToString(", ", "const BEFORE = [", "];") { "\"$it\"" })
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
    fun `marks a stop as held if the plugin already continued it`() {
        assertThat(sent("Stop", ""","stop_hook_active":false,"background_tasks":[]""")!!.held).isFalse()
        assertThat(sent("Stop", ""","stop_hook_active":true,"background_tasks":[]""")!!.held).isTrue()
    }

    @Test
    fun `session end lists a running subagent`() {
        val tasks = """[{"id":"$CHILD","type":"subagent","status":"running"},{"id":"shl_1","type":"shell","status":"running"}]"""
        val stop = sent("Stop", ""","stop_hook_active":false,"background_tasks":$tasks""")!!

        assertThat(stop.running).containsExactly(CHILD)
        assertThat(stop.listed).containsExactly("subagent:running:$CHILD", "shell:running:shl_1").inOrder()
        assertThat(sent("Stop", ""","stop_hook_active":false,"background_tasks":[]""")!!.running).isEmpty()
    }

    @Test
    fun `attributes subagent tool calls and stops to the subagent in the parent session`() {
        val shell = called("PostToolUse", "shell", "toolu_llmposter_5", """{"command":"ls","workdir":"/tmp"}""", IN_CHILD)
        val end = sent("SubagentStop", ""","stop_hook_active":false,"background_tasks":[]$IN_CHILD""")!!

        assertThat(shell.session).isEqualTo(SESSION)
        assertThat(shell.agent).isEqualTo(CHILD)
        assertThat(end.moment).isEqualTo(Moment.SUBAGENT_STOP)
        assertThat(end.session).isEqualTo(SESSION)
        assertThat(end.agent).isEqualTo(CHILD)
    }

    @Test
    fun `starting a subagent reads and writes no files`() {
        val started = called("PostToolUse", "subagent", "toolu_llmposter_3", SUBAGENT)

        assertThat(started.tool).isEqualTo("subagent")
        assertThat(started.agent).isNull()
        assertThat(started.edited).isEmpty()
        assertThat(started.command).isNull()
    }

    @Test
    fun `shell uses the session directory unless given an absolute directory`() {
        val shell = called("PreToolUse", "shell", "toolu_llmposter_9", SHELL)
        val elsewhere = called("PreToolUse", "shell", "toolu_llmposter_5", """{"command":"ls","workdir":"/tmp"}""")
        val relative = called("PreToolUse", "shell", "s", """{"command":"ls","workdir":"sub"}""")

        assertThat(shell.moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(shell.tool).isEqualTo("shell")
        assertThat(shell.command).isEqualTo("wc -l notes.txt")
        assertThat(shell.cwd).isEqualTo(Path.of("/repo"))
        assertThat(shell.edited).isEmpty()
        assertThat(elsewhere.cwd).isEqualTo(Path.of("/tmp"))
        assertThat(relative.cwd).isEqualTo(Path.of("/repo"))
    }

    @Test
    fun `treats the shell command as unknown for malformed input`() {
        val shell = called("PreToolUse", "shell", "s", """{"command":["ls"]}""")

        assertThat(shell.command).isNull()
        assertThat(shell.edited).isEmpty()
    }

    @Test
    fun `resolves read paths relative to the session directory`() {
        val read = called("PostToolUse", "read", "toolu_llmposter_12", READ)

        assertThat(read.moment).isEqualTo(Moment.AFTER_TOOL)
        assertThat(read.read).isEqualTo(Path.of("/repo/notes.txt"))
        assertThat(read.edited).isEmpty()
    }

    @Test
    fun `a write proposes its contents even if the file doesn't exist`() {
        val write = called("PreToolUse", "write", "toolu_llmposter_3", WRITE)

        assertThat(write.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(write.proposed(null)).isEqualTo("one\ntwo\n")
    }

    @Test
    fun `replaces one or all matches and proposes no edit if the text is missing`() {
        val edit = called("PreToolUse", "edit", "toolu_llmposter_6", EDIT)
        val every = called("PreToolUse", "edit", "e", """{"newString":"x","oldString":"o","path":"notes.txt","replaceAll":true}""")

        assertThat(edit.edited).containsExactly(Path.of("/repo/notes.txt"))
        assertThat(edit.proposed("one\none\n")).isEqualTo("uno\none\n")
        assertThat(every.proposed("one\ntwo\n")).isEqualTo("xne\ntwx\n")
        assertThat(
            called("PreToolUse", "edit", "e", """{"newString":"x","oldString":"o","path":"n","replaceAll":null}""").proposed("oo")
        ).isEqualTo("xo")
        assertThat(
            called("PreToolUse", "edit", "e", """{"newString":"x","oldString":"o","path":"n","replaceAll":false}""").proposed("oo")
        ).isEqualTo("xo")
        assertThat(edit.proposed("two\n")).isNull()
        assertThat(edit.proposed(null)).isNull()
    }

    @Test
    fun `reports an unknown change for a write without content or an edit without a complete replacement`() {
        val changes =
            listOf(
                called("PreToolUse", "write", "w", """{"path":"/r/A.kt"}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt"}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt","oldString":"a"}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt","newString":"b"}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt","oldString":"a","newString":7}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt","oldString":"a","newString":"b","replaceAll":"all"}"""),
                called("PreToolUse", "edit", "e", """{"path":"/r/A.kt","oldString":"a","newString":"b","replaceAll":[true]}"""),
                called("PreToolUse", "write", "w", """{"path":"/r/A.kt","content":{"text":"x"}}"""),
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
                called("PostToolUse", "edit", "e", """{"oldString":"a","newString":"b"}"""),
                called("PostToolUse", "write", "w", """{"path":7}"""),
                called("PostToolUse", "edit", "e", """{"path":null,"oldString":"a","newString":"b"}"""),
                called("PostToolUse", "read", "r", """{"path":["A.kt"]}"""),
                called("PostToolUse", "grep", "g", """{"path":"A.kt","command":"x"}"""),
            )

        calls.forEach {
            assertThat(it.edited).isEmpty()
            assertThat(it.read).isNull()
            assertThat(it.command).isNull()
        }
    }

    @Test
    fun `keeps OpenCode's tool call id before and after execution`() {
        assertThat(called("PreToolUse", "write", "toolu_llmposter_3", WRITE).mark).isEqualTo("toolu_llmposter_3")
        assertThat(called("PostToolUse", "write", "toolu_llmposter_3", WRITE).mark).isEqualTo("toolu_llmposter_3")
        assertThat(sent("PostToolUse", ""","tool_name":"write","tool_input":$WRITE""")!!.mark).isNull()
        assertThat(sent("PostToolUse", ""","tool_name":"write","tool_use_id":7""")!!.mark).isNull()
    }

    @Test
    fun `ignores events the plugin never sends`() {
        assertThat(sent("experimental.idle")).isNull()
    }

    @Test
    fun `passes worker feedback to the model as context and blocks a held stop with the reason`() {
        val after = called("PostToolUse", "write", "toolu_llmposter_3", WRITE)

        assertThat(OPENCODE.reply(after, Answer(advice = "a")))
            .isEqualTo("""{"hookSpecificOutput":{"hookEventName":"PostToolUse","additionalContext":"a"}}""")
        assertThat(OPENCODE.reply(sent("Stop")!!, Answer(hold = "r"))).isEqualTo("""{"decision":"block","reason":"r"}""")
        assertThat(OPENCODE.reply(sent("Stop")!!, Answer())).isEqualTo("{}")
    }
}
