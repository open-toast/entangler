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

package com.toasttab.entangler.harness.devin

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.harness.Answer
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Moment
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.util.ServiceLoader

private val DEVIN = Devin()

private fun event(tool: String, input: String): Event =
    DEVIN.event(
        HookPayload.read("""{"hook_event_name":"PreToolUse","cwd":"/repo","tool_name":"$tool","tool_input":$input}""")!!
    )!!

class DevinTest {
    @Test
    fun `worker discovers the harness through its service entry`() {
        assertThat(ServiceLoader.load(Harness::class.java).map { it.name }).containsExactly("devin")
    }

    @Test
    fun `reports every tool call`() {
        assertThat(DEVIN.setup.tellsEveryCall).isTrue()
    }

    @Test
    fun `marks events by tool call, prompt and session source and leaves them unmarked if all are missing`() {
        fun marked(event: String, more: String): String? =
            DEVIN.event(HookPayload.read("""{"hook_event_name":"$event","session_id":"s"$more}""")!!)!!.mark

        assertThat(marked("PostToolUse", ""","prompt_id":"p","tool_name":"write","tool_use_id":"t"""")).isEqualTo("t p false")
        assertThat(marked("Stop", ""","prompt_id":"p","stop_hook_active":true""")).isEqualTo("p true")
        assertThat(marked("SessionStart", ""","source":"startup"""")).isEqualTo("startup false")
        assertThat(marked("Stop", "")).isNull()
        assertThat(marked("Stop", ""","prompt_id":["p"]""")).isNull()
        assertThat(DEVIN.event(HookPayload(hookEventName = "Stop"))!!.mark).isNull()
    }

    @Test
    fun `blocking a turn at stop includes a reason`() {
        val stop = DEVIN.event(HookPayload.read("""{"hook_event_name":"Stop","session_id":"s"}""")!!)!!

        assertThat(DEVIN.reply(stop, Answer(hold = "r"))).isEqualTo("""{"decision":"block","reason":"r"}""")
    }

    @Test
    fun `exec is the shell tool and uses workdir when present`() {
        val plain = event("exec", """{"command":"./gradlew detekt"}""")
        val directed = event("exec", """{"command":"./gradlew detekt","workdir":"/other/repo"}""")
        val bash = event("Bash", """{"command":"ls"}""")

        assertThat(plain.command).isEqualTo("./gradlew detekt")
        assertThat(plain.cwd).isEqualTo(Path.of("/repo"))
        assertThat(directed.command).isEqualTo("./gradlew detekt")
        assertThat(directed.cwd).isEqualTo(Path.of("/other/repo"))
        assertThat(bash.command).isNull()
    }

    @Test
    fun `edit identifies the file and replaces only the first match`() {
        val edit = event("edit", """{"file_path":"a/B.kt","old_string":"x","new_string":"y"}""")

        assertThat(edit.edited).containsExactly(Path.of("/repo/a/B.kt"))
        assertThat(edit.proposed("x x")).isEqualTo("y x")
    }

    @Test
    fun `replace_all replaces every match`() {
        val edit = event("edit", """{"file_path":"/r/B.kt","old_string":"x","new_string":"y","replace_all":true}""")

        assertThat(edit.proposed("x x")).isEqualTo("y y")
    }

    @Test
    fun `edit proposes no change if the file or the text to replace is missing`() {
        val edit = event("edit", """{"file_path":"/r/B.kt","old_string":"z","new_string":"y"}""")

        assertThat(edit.proposed("x x")).isNull()
        assertThat(edit.proposed(null)).isNull()
    }

    @Test
    fun `a write proposes its contents even if the file doesn't exist`() {
        val write = event("write", """{"file_path":"/r/B.kt","content":"new"}""")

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
        val read = event("read", """{"file_path":"a/B.kt"}""")

        assertThat(read.read).isEqualTo(Path.of("/repo/a/B.kt"))
        assertThat(read.edited).isEmpty()
    }

    @Test
    fun `other tools report no tracked reads or writes`() {
        val search = event("grep", """{"pattern":"x","path":"a/B.kt"}""")

        assertThat(search.read).isNull()
        assertThat(search.edited).isEmpty()
        assertThat(search.proposed("x")).isNull()
    }

    @Test
    fun `parses payloads in Devin's format`() {
        val start =
            raw(
                """{"hook_event_name":"SessionStart","source":"resume","session_id":"devin-0123456789abcdef0123456789abcdef","prompt_id":"00000000-0000-4000-8000-000000000000"}"""
            )
        val write =
            raw(
                """{"hook_event_name":"PreToolUse","tool_name":"write","tool_input":{"content":"package demo\n\nfun hello() = \"a\"\nfun world() = \"b\"\n","file_path":"/tmp/entangler-hook-sample.kt"},"tool_use_id":"call_1","session_id":"devin-0123456789abcdef0123456789abcdef","prompt_id":"00000000-0000-4000-8000-000000000000"}"""
            )
        val read =
            raw(
                """{"hook_event_name":"PostToolUse","tool_name":"read","tool_input":{"file_path":"/tmp/entangler-hook-sample.kt"},"tool_use_id":"call_1","tool_response":{"success":true,"output":"<file-view path=\"/tmp/entangler-hook-sample.kt\" start_line=\"1\" end_line=\"4\" total_lines=\"4\">\n  1|package demo\n</file-view>","error":null},"session_id":"devin-0123456789abcdef0123456789abcdef","prompt_id":"00000000-0000-4000-8000-000000000000"}"""
            )
        val edit =
            raw(
                """{"hook_event_name":"PostToolUse","tool_name":"edit","tool_input":{"file_path":"/tmp/entangler-hook-sample.kt","new_string":"fun hello() = \"x\"","old_string":"fun hello() = \"a\""},"tool_use_id":"call_1","tool_response":{"success":true,"output":"The file /tmp/entangler-hook-sample.kt has been updated.","error":null},"session_id":"devin-0123456789abcdef0123456789abcdef","prompt_id":"00000000-0000-4000-8000-000000000000"}"""
            )
        val multi =
            raw(
                """{"hook_event_name":"PreToolUse","tool_name":"MultiEdit","tool_input":{"edits":[{"new_string":"fun hello() = \"y\"","old_string":"fun hello() = \"x\""},{"new_string":"fun world() = \"z\"","old_string":"fun world() = \"b\""}],"file_path":"/tmp/entangler-hook-sample.kt"},"tool_use_id":"call_1","session_id":"devin-0123456789abcdef0123456789abcdef","prompt_id":"00000000-0000-4000-8000-000000000000"}"""
            )
        val exec =
            raw(
                """{"hook_event_name":"PreToolUse","tool_name":"exec","tool_input":{"command":"echo ok","workdir":"/home/ubuntu/repos/entangler"},"tool_use_id":"call_1","session_id":"devin-0123456789abcdef0123456789abcdef","prompt_id":"00000000-0000-4000-8000-000000000000"}"""
            )

        assertThat(start.moment).isEqualTo(Moment.SESSION_START)
        assertThat(start.session).isEqualTo("devin-0123456789abcdef0123456789abcdef")
        assertThat(start.cwd).isNull()
        assertThat(write.moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(write.edited).containsExactly(Path.of("/tmp/entangler-hook-sample.kt"))
        assertThat(write.proposed(null)).contains("fun hello() = \"a\"")
        assertThat(read.moment).isEqualTo(Moment.AFTER_TOOL)
        assertThat(read.read).isEqualTo(Path.of("/tmp/entangler-hook-sample.kt"))
        assertThat(edit.moment).isEqualTo(Moment.AFTER_TOOL)
        assertThat(edit.edited).containsExactly(Path.of("/tmp/entangler-hook-sample.kt"))
        assertThat(edit.proposed("fun hello() = \"a\"")).isEqualTo("fun hello() = \"x\"")
        assertThat(multi.moment).isEqualTo(Moment.BEFORE_TOOL)
        assertThat(multi.proposed("fun hello() = \"x\"\nfun world() = \"b\""))
            .isEqualTo("fun hello() = \"y\"\nfun world() = \"z\"")
        assertThat(exec.command).isEqualTo("echo ok")
        assertThat(exec.cwd).isEqualTo(Path.of("/home/ubuntu/repos/entangler"))
    }
}

private fun raw(json: String): Event =
    DEVIN.event(HookPayload.read(json)!!)!!
