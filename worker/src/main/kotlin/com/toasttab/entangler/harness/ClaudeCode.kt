package com.toasttab.entangler.harness

import com.toasttab.entangler.bool
import com.toasttab.entangler.list
import com.toasttab.entangler.str
import kotlinx.serialization.json.JsonObject

internal object ClaudeCode : HookHarness() {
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
            ),
            server = null,
            changed = "Claude Code: no additional setup. Open sessions pick the hooks up too.",
        )

    override fun written(tool: String, input: JsonObject): List<String> =
        if (tool in EDITORS) listOfNotNull(input.str("file_path")) else emptyList()

    override fun read(tool: String, input: JsonObject): String? =
        if (tool == "Read") input.str("file_path") else null

    override fun proposed(tool: String, input: JsonObject, current: String?): String? =
        when (tool) {
            "Write" -> input.str("content")
            "Edit" -> current?.let { replace(it, input) }
            "MultiEdit" -> input.list("edits").filterIsInstance<JsonObject>().fold(current) { text, edit -> text?.let { replace(it, edit) } }
            else -> null
        }

    private fun replace(text: String, edit: JsonObject): String? {
        val old = edit.str("old_string") ?: return null
        val new = edit.str("new_string") ?: return null
        val index = text.indexOf(old)
        return when {
            index < 0 -> null
            edit.bool("replace_all") -> text.replace(old, new)
            else -> text.substring(0, index) + new + text.substring(index + old.length)
        }
    }
}

private val EDITORS = setOf("Edit", "Write", "MultiEdit")
