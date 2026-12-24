package com.toasttab.entangler.harness

import com.toasttab.entangler.bool
import com.toasttab.entangler.list
import com.toasttab.entangler.obj
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path

internal class HookEvent(
    val harness: String,
    val name: String,
    val session: String,
    val cwd: Path?,
    val tool: String?,
    val input: JsonObject?,
    val stopHookActive: Boolean,
) {
    val editsFiles: Boolean = tool in EDIT_TOOLS

    val command: String? = if (tool == "Bash") input?.str("command") else null

    fun editedFiles(): List<Path> =
        when (tool) {
            "Edit", "Write", "MultiEdit" -> listOfNotNull(input?.str("file_path")?.let(::resolve))
            "apply_patch" -> PATCH_FILE.findAll(input?.str("command") ?: input?.str("patch").orEmpty()).map { resolve(it.groupValues[1].trim()) }.toList()
            else -> emptyList()
        }

    fun readFile(): Path? =
        if (tool == "Read") input?.str("file_path")?.let(::resolve) else null

    fun proposedContent(current: String?): String? =
        when (tool) {
            "Write" -> input?.str("content")
            "Edit" -> current?.let { replace(it, input) }
            "MultiEdit" -> input?.list("edits")?.filterIsInstance<JsonObject>()?.fold(current) { text, edit -> text?.let { replace(it, edit) } }
            else -> null
        }

    private fun replace(text: String, edit: JsonObject?): String? {
        val old = edit?.str("old_string") ?: return null
        val new = edit.str("new_string") ?: return null
        val index = text.indexOf(old)
        return when {
            index < 0 -> null
            edit.bool("replace_all") -> text.replace(old, new)
            else -> text.substring(0, index) + new + text.substring(index + old.length)
        }
    }

    private fun resolve(path: String): Path =
        (cwd?.resolve(path) ?: Path.of(path)).toAbsolutePath().normalize()

    companion object {
        fun parse(harness: String, payload: JsonObject): HookEvent =
            HookEvent(
                harness = harness,
                name = payload.str("hook_event_name") ?: payload.str("event").orEmpty(),
                session = payload.str("session_id") ?: "unknown",
                cwd = payload.str("cwd")?.let(Path::of),
                tool = payload.str("tool_name"),
                input = payload.obj("tool_input"),
                stopHookActive = payload.bool("stop_hook_active"),
            )
    }
}

internal object Replies {
    const val NONE = "{}"

    fun context(event: String, text: String): String =
        buildJsonObject {
            putJsonObject("hookSpecificOutput") {
                put("hookEventName", event)
                put("additionalContext", text)
            }
        }.toString()

    fun block(reason: String): String =
        buildJsonObject {
            put("decision", "block")
            put("reason", reason)
        }.toString()

    fun deny(reason: String): String =
        buildJsonObject {
            putJsonObject("hookSpecificOutput") {
                put("hookEventName", "PreToolUse")
                put("permissionDecision", "deny")
                put("permissionDecisionReason", reason)
            }
        }.toString()

    /**
     * Codex requires `allow` to accept [input] but grants no permission for it. Omit it in Claude Code because it approves the
     * tool call.
     */
    fun rewrite(harness: String, input: JsonObject, note: String): String =
        buildJsonObject {
            putJsonObject("hookSpecificOutput") {
                put("hookEventName", "PreToolUse")
                if (harness == "codex") {
                    put("permissionDecision", "allow")
                }
                put("updatedInput", input)
                put("additionalContext", note)
            }
        }.toString()

    fun notice(reply: String, message: String): String =
        JsonObject(parseObject(reply).orEmpty() + ("systemMessage" to JsonPrimitive(message))).toString()
}

private val EDIT_TOOLS = setOf("Edit", "Write", "MultiEdit", "apply_patch")
private val PATCH_FILE = Regex("""(?m)^\*\*\* (?:Update|Add) File: (.+)$""")
