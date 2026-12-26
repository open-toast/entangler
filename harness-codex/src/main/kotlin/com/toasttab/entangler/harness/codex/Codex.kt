package com.toasttab.entangler.harness.codex

import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookHarness
import com.toasttab.entangler.harness.McpTool
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.Server
import com.toasttab.entangler.harness.Setup
import kotlinx.serialization.json.JsonObject

/**
 * Use the launcher for session start because Codex hasn't connected to the MCP server yet.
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

    override fun written(tool: String, input: JsonObject): List<String> =
        if (tool == PATCH) {
            PATCH_FILE.findAll(input.text("command") ?: input.text("patch").orEmpty()).map { it.groupValues[1].trim() }.toList()
        } else {
            emptyList()
        }
}

private const val PATCH = "apply_patch"
private const val TOOLS = "Bash|$PATCH"
private val PATCH_FILE = Regex("""(?m)^\*\*\* (?:Update|Add) File: (.+)$""")
private const val SERVER = "[mcp_servers.entangler]\ncommand = \"/bin/sh\"\nargs = [\"-c\", \"exec ~/.entangler/bin/entangle-mcp\"]"
private const val TRUST =
    "Codex: the hooks stay off until you trust them. Choose \"Trust all and continue\" when Codex next opens, in each Codex " +
        "home you use."
