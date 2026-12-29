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

package com.toasttab.entangler

import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.claude.ClaudeCode
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State

private const val EDIT_LINES = 40

@State(Scope.Benchmark)
class HookEventBenchmark {
    private val harness = ClaudeCode()
    private val before = "        logger.info { \\\"count=\$count\\\" }\\n".repeat(EDIT_LINES)
    private val after = "        logger.debug { \\\"count=\$count\\\" }\\n".repeat(EDIT_LINES)
    private val payload =
        """{"hook_event_name":"PreToolUse","session_id":"0b0c4e8e-5c0f-4c59-a8f6-1f2d7f1b9a10","cwd":"/repo","tool_name":"Edit",""" +
            """"tool_input":{"file_path":"/repo/app/src/main/java/com/example/app/Totals.kt","old_string":"$before","new_string":"$after"}}"""

    @Benchmark
    fun parse(): Any =
        harness.event(HookPayload.read(payload)!!)!!
}
