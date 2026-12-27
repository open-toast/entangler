package com.toasttab.entangler.harness.claude

import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Hook
import com.toasttab.entangler.harness.HookHarness
import com.toasttab.entangler.harness.Http
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.Setup
import kotlinx.serialization.json.JsonObject

/**
 * Claude Code harness. Session starts and prompts go through the launcher, which starts the worker if needed. Claude Code
 * sends all other events directly over HTTP, including one after every tool call. It loads new hooks automatically. Subagent
 * tool calls identify both the session and the subagent. When the worker blocks a turn or subagent from ending, Claude Code
 * passes the reason as context so the agent can continue. The user doesn't see it.
 */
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

    override fun written(tool: String, input: JsonObject): List<String> =
        if (tool in EDITORS) listOfNotNull(input.text("file_path")) else emptyList()

    override fun read(tool: String, input: JsonObject): String? =
        if (tool == "Read") input.text("file_path") else null

    override fun proposed(tool: String, input: JsonObject, current: String?): String? =
        when (tool) {
            "Write" -> input.text("content")
            "Edit" -> current?.let { replace(it, input) }
            "MultiEdit" -> input.objects("edits").fold(current) { text, edit -> text?.let { replace(it, edit) } }
            else -> null
        }

    private fun replace(text: String, edit: JsonObject): String? {
        val old = edit.text("old_string") ?: return null
        val new = edit.text("new_string") ?: return null
        val index = text.indexOf(old)
        return when {
            index < 0 -> null
            edit.flag("replace_all") -> text.replace(old, new)
            else -> text.substring(0, index) + new + text.substring(index + old.length)
        }
    }
}

private val EDITORS = setOf("Edit", "Write", "MultiEdit")
