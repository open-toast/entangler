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

import com.toasttab.entangler.harness.HookPayload
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Settings for a headless session with [harness] (`claude`, `codex`, `devin`, `agy`, `pi` or `opencode`). The executable
 * [command] defaults to the harness name. Claude Code defaults to haiku for [model]. Other harnesses choose their own
 * defaults.
 *
 * Devin approves all tool calls automatically and can run unattended in an untrusted directory. Antigravity prints events and
 * runs in `auto` mode, which allows shell commands. pi runs tools without approval, prints events and saves no session.
 * OpenCode starts its own server, approves anything its settings don't deny and prints events.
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
        val chosen = model?.let { listOf("--model", it) }.orEmpty()
        when (harness) {
            "claude" ->
                return listOf(command ?: "claude", "-p", prompt, "--strict-mcp-config", "--model", model ?: "haiku") +
                    listOf("--allowedTools", tools, "--output-format", "stream-json", "--verbose") +
                    listOf("--no-session-persistence", "--max-budget-usd", budget)

            "devin" ->
                return listOf(command ?: "devin", "-p", prompt, "--permission-mode", "dangerous", "--respect-workspace-trust", "false") + chosen

            "agy" -> return listOf(command ?: "agy", "-p", prompt, "--mode", "auto", "--output-format", "stream-json") + chosen

            "pi" -> return listOf(command ?: "pi", "-p", prompt, "--mode", "json", "--no-session") + chosen

            "opencode" -> return listOf(command ?: "opencode", "run", "--standalone", "--auto", "--format", "json") + chosen + prompt
        }
        val caches =
            writable?.let { home ->
                val roots = CACHES.joinToString(", ", "[", "]") { Json.encodeToString(String.serializer(), "$home/$it") }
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
fun hookEvent(session: String, cwd: String, name: String, command: String? = null): HookPayload =
    HookPayload(
        hookEventName = name,
        sessionId = session,
        cwd = cwd,
        toolName = command?.let { "Bash" },
        toolInput = command?.let { Json.encodeToJsonElement(ShellInput.serializer(), ShellInput(it)) },
    )

@Serializable
private class ShellInput(
    val command: String
)

private val CACHES = listOf(".gradle", ".android", ".kotlin")
