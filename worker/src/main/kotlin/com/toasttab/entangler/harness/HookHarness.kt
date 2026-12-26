package com.toasttab.entangler.harness

import com.toasttab.entangler.bool
import com.toasttab.entangler.obj
import com.toasttab.entangler.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path

internal abstract class HookHarness : Harness {
    protected abstract fun written(tool: String, input: JsonObject): List<String>

    protected open fun read(tool: String, input: JsonObject): String? =
        null

    protected open fun proposed(tool: String, input: JsonObject, current: String?): String? =
        null

    final override fun event(payload: JsonObject): Event? {
        val moment = MOMENTS[payload.str("hook_event_name") ?: payload.str("event")] ?: return null
        val cwd = payload.str("cwd")?.let(Path::of)
        val tool = payload.str("tool_name")
        val input = payload.obj("tool_input")
        val resolve = { path: String -> (cwd?.resolve(path) ?: Path.of(path)).toAbsolutePath().normalize() }
        return Event(
            harness = this,
            moment = moment,
            session = payload.str("session_id") ?: "unknown",
            cwd = cwd,
            tool = tool,
            command = if (tool == SHELL) input?.str("command") else null,
            edited = if (tool == null || input == null) emptyList() else written(tool, input).map(resolve),
            read = if (tool == null || input == null) null else read(tool, input)?.let(resolve),
            held = payload.bool("stop_hook_active"),
            proposed = { current -> if (tool == null || input == null) null else proposed(tool, input, current) },
        )
    }

    final override fun reply(event: Event, answer: Answer): String {
        val output =
            when {
                answer.hold != null ->
                    buildJsonObject {
                        put("decision", "block")
                        put("reason", answer.hold)
                    }

                answer.advice != null ->
                    buildJsonObject {
                        putJsonObject("hookSpecificOutput") {
                            put("hookEventName", event.moment.label)
                            put("additionalContext", answer.advice)
                        }
                    }

                else -> JsonObject(emptyMap())
            }
        return (if (answer.notice == null) output else JsonObject(output + ("systemMessage" to JsonPrimitive(answer.notice)))).toString()
    }
}

private val MOMENTS = Moment.entries.associateBy { it.label }
private const val SHELL = "Bash"
