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

package com.toasttab.entangler.harness.codex

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Moment
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader

private const val PATCH =
    "*** Begin Patch\\n*** Update File: /repo/a/B.kt\\n@@\\n-x\\n+y\\n*** Add File: c/D.kt\\n+z\\n*** Delete File: e/F.kt\\n*** End Patch"
private val CODEX = Codex()

private fun event(tool: String, input: String): Event =
    CODEX.event(HookPayload.read("""{"event":"PostToolUse","cwd":"/repo","tool_name":"$tool","tool_input":$input}""")!!)!!

class CodexTest {
    @Test
    fun `tags tool events with the tool call when present and leaves others untagged`() {
        fun marked(event: String, more: String): String? =
            CODEX.event(HookPayload.read("""{"event":"$event","session_id":"s"$more}""")!!)!!.mark

        assertThat(marked("PreToolUse", ""","tool_name":"Bash","tool_use_id":"t"""")).isEqualTo("t")
        assertThat(marked("PostToolUse", ""","tool_name":"Bash","tool_use_id":"t"""")).isEqualTo("t")
        assertThat(marked("PostToolUse", ""","tool_name":"Bash"""")).isNull()
        assertThat(marked("PostToolUse", ""","tool_name":"Bash","tool_use_id":7""")).isNull()
        assertThat(marked("Stop", "")).isNull()
    }

    @Test
    fun `worker discovers the harness through its service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("codex")
    }

    @Test
    fun `reports only shell commands and patches`() {
        assertThat(CODEX.setup.tellsEveryCall).isFalse()
    }

    @Test
    fun `blocks the turn from ending and registers no subagent stop hook`() {
        val stop = CODEX.event(HookPayload.read("""{"event":"Stop","session_id":"s"}""")!!)!!

        assertThat(CODEX.reply(stop, Answer(hold = "r"))).isEqualTo("""{"decision":"block","reason":"r"}""")
        assertThat(CODEX.setup.hooks.map { it.moment }).doesNotContain(Moment.SUBAGENT_STOP)
    }

    @Test
    fun `patches under either key list updated and added files and report no shell command`() {
        val command = event("apply_patch", """{"command":"$PATCH"}""")
        val patch = event("apply_patch", """{"patch":"$PATCH"}""")

        assertThat(command.edited).containsExactly(Path.of("/repo/a/B.kt"), Path.of("/repo/c/D.kt")).inOrder()
        assertThat(patch.edited).isEqualTo(command.edited)
        assertThat(command.command).isNull()
        assertThat(command.proposed("x")).isNull()
    }

    @Test
    fun `shell commands report no writes in advance`() {
        val shell = event("Bash", """{"command":"ls"}""")

        assertThat(shell.command).isEqualTo("ls")
        assertThat(shell.edited).isEmpty()
    }

    @Test
    fun `tools other than shell and patch write no files and run no commands`() {
        val viewed = event("view_image", """{"path":"/repo/shot.png","command":"ls"}""")

        assertThat(viewed.edited).isEmpty()
        assertThat(viewed.command).isNull()
        assertThat(viewed.tool).isEqualTo("view_image")
    }
}
