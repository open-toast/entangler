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

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * A hook payload in Claude Code's format. All fields are optional. Unknown fields are ignored.
 *
 * @property hookEventName the event name. MCP tool calls use [event] instead
 * @property sessionId the session ID assigned by the harness
 * @property agentId the subagent's ID, omitted for the session's main agent
 * @property cwd the session's working directory
 * @property toolName the harness's name for the tool being called
 * @property toolInput the arguments passed to the tool. Their format depends on the harness and the tool
 * @property stopHookActive whether a hook has already blocked this turn or subagent from stopping
 * @property backgroundTasks tasks still running in the background, or null if the harness omits them
 * @property raw the complete object as sent, for harnesses with their own payload format
 */
@Serializable
data class HookPayload(
    @SerialName("hook_event_name") val hookEventName: String? = null,
    val event: String? = null,
    @SerialName("session_id") val sessionId: String? = null,
    @SerialName("agent_id") val agentId: String? = null,
    val cwd: String? = null,
    @SerialName("tool_name") val toolName: String? = null,
    @SerialName("tool_input") val toolInput: JsonElement? = null,
    @SerialName("stop_hook_active") val stopHookActive: Boolean = false,
    @SerialName("background_tasks") val backgroundTasks: List<BackgroundTask>? = null,
    @Transient val raw: JsonObject? = null,
) {
    /** Serializes the payload in the harness format, omitting absent fields. */
    fun print(): String =
        FORMAT.encodeToString(serializer(), this)

    @Suppress("NoRawJson")
    companion object {
        /** Parses [text] as a hook payload, returning null if the JSON is invalid or has the wrong format. */
        fun read(text: String): HookPayload? =
            try {
                read(FORMAT.parseToJsonElement(text))
            } catch (_: SerializationException) {
                null
            }

        /** Decodes [element] as a hook payload, returning null if it has the wrong format. */
        fun read(element: JsonElement): HookPayload? =
            try {
                FORMAT.decodeFromJsonElement<HookPayload>(element).copy(raw = element as? JsonObject)
            } catch (_: SerializationException) {
                null
            }
    }
}

/**
 * A background task identified by its [id] and harness-defined [type]. A task with no [status] is treated as
 * running.
 */
@Serializable
data class BackgroundTask(
    val id: String? = null,
    val type: String? = null,
    val status: String? = null
)

/**
 * A hook reply in Claude Code's JSON format. A reply with no fields set prints as an empty object.
 *
 * @property decision `block` to prevent the turn from ending for the given [reason]
 * @property hookSpecificOutput context for the agent, or null if there is none
 * @property systemMessage a line of text for the user
 */
@Serializable
data class HookReply(
    val decision: String? = null,
    val reason: String? = null,
    val hookSpecificOutput: HookOutput? = null,
    val systemMessage: String? = null,
) {
    /** Returns the JSON reply the hook prints. */
    fun print(): String =
        FORMAT.encodeToString(this)

    companion object {
        /** Parses [text] as a hook reply, returning null if the JSON is invalid or has the wrong format. */
        fun read(text: String): HookReply? =
            try {
                FORMAT.decodeFromString<HookReply>(text)
            } catch (_: SerializationException) {
                null
            }
    }
}

/** The [additionalContext] the hook gives the agent for the [hookEventName] event. */
@Serializable
data class HookOutput(
    val hookEventName: String,
    val additionalContext: String
)

internal val FORMAT =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }
