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

import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookHarness
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.harness.ToolCall
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Devin's hook harness. Devin supports only command and prompt hooks, so every hook runs through the launcher.
 *
 * The local CLI and Desktop read user hooks from `~/.config/devin/config.json`. Cloud sessions read the same definitions from
 * a plugin's `hooks.json`.
 *
 * To block a stop, the harness returns `decision: block` with a reason.
 *
 * Installing the same hooks at both the user and plugin levels delivers each event twice. The harness tags each event with its
 * tool call or prompt to identify duplicates.
 */
class Devin : HookHarness() {
    override val name = "devin"
    override val title = "Devin"
    override val setup =
        Setup(
            directory = ".config/devin",
            file = "config.json",
            owned = false,
            hooks =
            listOf(
                Hook(Moment.SESSION_START, null, Command(15, PROJECT_DIRECTORY)),
                Hook(Moment.PROMPT, null, Command(15, PROJECT_DIRECTORY)),
                Hook(Moment.BEFORE_TOOL, BEFORE_TOOLS, Command(30, PROJECT_DIRECTORY)),
                Hook(Moment.AFTER_TOOL, null, Command(5, PROJECT_DIRECTORY)),
                Hook(Moment.STOP, null, Command(60, PROJECT_DIRECTORY)),
            ),
            server = null,
            changed = "Devin: no additional setup. New sessions pick the hooks up.",
        )

    override fun mark(payload: HookPayload): String? {
        val told = payload.raw?.let { decode(Told.serializer(), it) } ?: return null
        val marks = listOfNotNull(told.call, told.prompt, told.source)
        return if (marks.isEmpty()) null else (marks + payload.stopHookActive).joinToString(" ")
    }

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "exec" -> decode(ExecInput.serializer(), input)?.let { ToolCall.Shell(it.command, it.workdir) } ?: ToolCall.Shell(null)
            "read" -> read(input)
            "write" -> write(input)
            "edit" -> edit(input)
            "MultiEdit" -> multiEdit(input)
            else -> ToolCall.Other
        }
}

@Serializable
private class Told @SkippedByGeneratedSerializer constructor() {
    @SerialName("tool_use_id")
    val call: String? = null

    @SerialName("prompt_id")
    val prompt: String? = null
    val source: String? = null
}

@Serializable
private class ExecInput @SkippedByGeneratedSerializer constructor() {
    val command: String? = null
    val workdir: String? = null
}

private const val PROJECT_DIRECTORY = "DEVIN_PROJECT_DIR"
private const val BEFORE_TOOLS = "^(edit|write|MultiEdit|exec)$"
