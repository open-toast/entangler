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

import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookHarness
import com.toasttab.entangler.harness.McpTool
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.Server
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.harness.ToolCall
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * The Codex hook harness. Session start runs the launcher before Codex connects to the MCP server. Other events call the
 * worker's MCP tool. Tool events cover only shell commands and patches. New or changed hooks stay disabled until the user
 * trusts them.
 */
class Codex : HookHarness() {
    override val name = "codex"
    override val title = "Codex"
    override val setup =
        Setup(
            directory = ".codex",
            file = "hooks.json",
            owned = true,
            hooks =
            listOf(
                Hook(Moment.SESSION_START, null, Command(15)),
                Hook(Moment.PROMPT, null, McpTool(10, "prompt", "turn_id")),
                Hook(Moment.BEFORE_TOOL, TOOLS, McpTool(30, "tool_name", "tool_input", "tool_use_id", "turn_id")),
                Hook(Moment.AFTER_TOOL, TOOLS, McpTool(10, "tool_name", "tool_input", "tool_response", "tool_use_id", "turn_id")),
                Hook(Moment.STOP, null, McpTool(60, "stop_hook_active", "turn_id")),
            ),
            server = Server("config.toml", SERVER),
            changed = TRUST,
        )

    override fun call(tool: String, input: JsonObject): ToolCall =
        when (tool) {
            "Bash" -> shell(input)
            PATCH -> ToolCall.Change(PATCH_FILE.findAll(patch(input)).map { it.groupValues[1].trim() }.toList())
            else -> ToolCall.Other
        }

    private fun patch(input: JsonObject): String =
        decode(PatchInput.serializer(), input)?.let { it.command ?: it.patch }.orEmpty()
}

@Serializable
private class PatchInput @SkippedByGeneratedSerializer constructor() {
    val command: String? = null
    val patch: String? = null
}

private const val PATCH = "apply_patch"
private const val TOOLS = "Bash|$PATCH"
private val PATCH_FILE = Regex("""(?m)^\*\*\* (?:Update|Add) File: (.+)$""")
private const val SERVER = "[mcp_servers.entangler]\ncommand = \"/bin/sh\"\nargs = [\"-c\", \"exec ~/.entangler/bin/entangle-mcp\"]"
private const val TRUST =
    "Codex: the hooks stay off until you trust them. Choose \"Trust all and continue\" when Codex next opens, in each Codex " +
        "home you use."
