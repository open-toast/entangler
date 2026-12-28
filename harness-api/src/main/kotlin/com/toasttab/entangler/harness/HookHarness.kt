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

package com.toasttab.entangler.harness

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path

/**
 * A base class for harnesses that use Claude Code's hook format. Codex also uses this format. Each payload identifies the
 * event, session, session directory and tool call. Hooks print JSON objects. Subclasses specify which files each tool reads and
 * writes.
 */
abstract class HookHarness : Harness {
    protected abstract fun written(tool: String, input: JsonObject): List<String>

    protected open fun read(tool: String, input: JsonObject): String? =
        null

    protected open fun proposed(tool: String, input: JsonObject, current: String?): String? =
        null

    protected open val shell: String = "Bash"

    protected open fun workdir(tool: String, input: JsonObject): String? =
        null

    protected open val holdsWithContext = false

    protected fun JsonObject.text(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    protected fun JsonObject.flag(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

    protected fun JsonObject.objects(key: String): List<JsonObject> =
        (this[key] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    final override fun event(payload: JsonObject): Event? {
        val moment = MOMENTS[payload.text("hook_event_name") ?: payload.text("event")] ?: return null
        val tool = payload.text("tool_name")
        val input = payload["tool_input"] as? JsonObject
        val cwd = ((if (tool != null && input != null) workdir(tool, input) else null) ?: payload.text("cwd"))?.let(Path::of)
        val resolve = { path: String -> (cwd?.resolve(path) ?: Path.of(path)).toAbsolutePath().normalize() }
        return Event(
            harness = this,
            moment = moment,
            session = payload.text("session_id") ?: "unknown",
            agent = payload.text("agent_id"),
            cwd = cwd,
            tool = tool,
            command = if (tool == shell) input?.text("command") else null,
            edited = if (tool == null || input == null) emptyList() else written(tool, input).map(resolve),
            read = if (tool == null || input == null) null else read(tool, input)?.let(resolve),
            held = payload.flag("stop_hook_active"),
            running = running(payload),
            listed = payload.objects("background_tasks").map { "${it.text("type")}:${it.text("status")}:${it.text("id")}" },
            proposed = { current -> if (tool == null || input == null) null else proposed(tool, input, current) },
        )
    }

    private fun running(payload: JsonObject): Set<String>? =
        (payload["background_tasks"] as? JsonArray)?.filterIsInstance<JsonObject>()
            ?.filter { it.text("type") == "subagent" && (it.text("status") ?: "running") == "running" }
            ?.mapNotNullTo(mutableSetOf()) { it.text("id") }

    final override fun reply(event: Event, answer: Answer): String {
        val context = if (holdsWithContext) answer.hold ?: answer.advice else answer.advice
        val output =
            when {
                answer.hold != null && !holdsWithContext ->
                    buildJsonObject {
                        put("decision", "block")
                        put("reason", answer.hold)
                    }

                context != null ->
                    buildJsonObject {
                        putJsonObject("hookSpecificOutput") {
                            put("hookEventName", event.moment.label)
                            put("additionalContext", context)
                        }
                    }

                else -> JsonObject(emptyMap())
            }
        return (if (answer.notice == null) output else JsonObject(output + ("systemMessage" to JsonPrimitive(answer.notice)))).toString()
    }
}

private val MOMENTS = Moment.entries.associateBy { it.label }
