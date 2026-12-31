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

import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookHarness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Http
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.harness.ToolCall
import kotlinx.serialization.json.JsonObject

/** Claude Code harness. Claude Code passes the reason for a hold to the agent as context and hides it from the user. */
class ClaudeCode : HookHarness() {
    override val name = "claude"
    override val title = "Claude Code"
    override val setup =
        Setup(
            directory = ".claude",
            file = "settings.json",
            owned = false,
            hooks =
            listOf(
                Hook(Moment.SESSION_START, null, Command(15)),
                Hook(Moment.PROMPT, null, Command(15)),
                Hook(Moment.BEFORE_TOOL, "Edit|Write|MultiEdit|Bash", Http(30)),
                Hook(Moment.AFTER_TOOL, null, Http(5)),
                Hook(Moment.STOP, null, Http(60)),
                Hook(Moment.SUBAGENT_STOP, null, Http(60)),
            ),
            server = null,
            changed = "Claude Code: no additional setup. Open sessions pick the hooks up too.",
        )

    override val holdsWithContext = true

    override fun mark(payload: HookPayload): String? =
        toolCall(payload)

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "Bash" -> shell(input)
            "Read" -> read(input)
            "Write" -> write(input)
            "Edit" -> edit(input)
            "MultiEdit" -> multiEdit(input)
            else -> ToolCall.Other
        }
}
