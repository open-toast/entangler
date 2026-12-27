package com.toasttab.entangler.regression

import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path

internal enum class Effect { TOLD, NOTHING, BLOCKED }

internal data class Reply(
    val effect: Effect,
    val text: String,
    val intervened: List<String>,
)

internal fun replyOf(reply: JsonObject): Reply {
    val specific = reply.child("hookSpecificOutput")
    val intervened = INTERVENTIONS.filter { it in specific }
    val context = specific.text("additionalContext").orEmpty()
    return when {
        reply.text("decision") == "block" -> Reply(Effect.BLOCKED, reply.text("reason").orEmpty(), intervened)
        context.isNotEmpty() -> Reply(Effect.TOLD, context, intervened)
        else -> Reply(Effect.NOTHING, context, intervened)
    }
}

internal class HookSession(
    private val ask: (String) -> String,
    private val session: String,
    private val directory: Path,
) {
    private val interventions = mutableListOf<String>()

    val intervened: List<String> = interventions

    fun hook(name: String, command: String? = null): Reply {
        val event =
            buildJsonObject {
                put("session_id", session)
                put("cwd", directory.toString())
                put("hook_event_name", name)
                if (command != null) {
                    put("tool_name", "Bash")
                    putJsonObject("tool_input") { put("command", command) }
                }
            }
        val reply = replyOf(Json.parseToJsonElement(ask("HOOK claude\n$event").ifEmpty { "{}" }).jsonObject)
        interventions += reply.intervened
        return reply
    }
}

internal fun named(text: String, launcher: String): List<String> =
    Regex(Regex.escape(launcher) + " ([a-z-]+)").findAll(text).map { it.groupValues[1] }.toList()

private val INTERVENTIONS = listOf("permissionDecision", "updatedInput")
