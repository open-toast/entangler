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

package com.toasttab.entangler.client

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/**
 * Settings for a headless session with [harness] (`claude` or `codex`). The executable defaults to the harness name. Claude
 * Code defaults to haiku for [model]. Codex chooses its own default.
 *
 * Claude Code can use [tools] and spend up to [budget] dollars. Codex runs in [sandbox]. If [directory] is set, Codex runs
 * there even outside a Git repository. If [writable] is set, Codex can access the network and write to build caches under that
 * home directory.
 */
data class Headless(
    val harness: String,
    val command: String?,
    val model: String?,
    val tools: String,
    val budget: String,
    val sandbox: String = "workspace-write",
    val directory: String? = null,
    val writable: String? = null,
) {
    /** Returns the command line to start a session with [prompt]. */
    fun words(prompt: String): List<String> {
        if (harness == "claude") {
            return listOf(command ?: "claude", "-p", prompt, "--strict-mcp-config", "--model", model ?: "haiku") +
                listOf("--allowedTools", tools, "--output-format", "stream-json", "--verbose") +
                listOf("--no-session-persistence", "--max-budget-usd", budget)
        }
        val caches =
            writable?.let { home ->
                val roots = CACHES.joinToString(", ", "[", "]") { JsonPrimitive("$home/$it").toString() }
                listOf("-c", "sandbox_workspace_write.network_access=true", "-c", "sandbox_workspace_write.writable_roots=$roots")
            }
        return listOf(command ?: "codex", "exec", "--json", "--ephemeral") +
            listOfNotNull("--skip-git-repo-check".takeIf { directory != null }) +
            listOf("-s", sandbox) +
            model?.let { listOf("-m", it) }.orEmpty() +
            caches.orEmpty() +
            directory?.let { listOf("-C", it) }.orEmpty() +
            prompt
    }
}

/**
 * Builds the [name] hook event as the harness would send it for session [session] started in [cwd]. Includes the shell
 * [command] if supplied.
 */
fun hookEvent(session: String, cwd: String, name: String, command: String? = null): JsonObject =
    buildJsonObject {
        put("session_id", session)
        put("cwd", cwd)
        put("hook_event_name", name)
        if (command != null) {
            put("tool_name", "Bash")
            putJsonObject("tool_input") { put("command", command) }
        }
    }

private val CACHES = listOf(".gradle", ".android", ".kotlin")
