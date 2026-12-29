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

package com.toasttab.entangler.regression

import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.refusal
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import kotlin.io.path.createDirectories
import kotlin.io.path.isExecutable
import kotlin.io.path.writeText

/**
 * Avoid consecutive tool calls. llmposter 0.5.0 rejects requests when the last two user messages are both tool results.
 */
internal fun script(shell: String, described: Boolean): Script {
    val held = "\$..[?search(@.text, 'static-analysis findings from this session') && search(@.text, '${Scratch.NAME}')]"
    val problems = called(shell, written(Scratch.PROBLEMS), "Write the class".takeIf { described })
    val clean = called(shell, written(Scratch.CLEAN), "Write the class the analyzers pass".takeIf { described })
    return Script(
        listOf(
            turn(shell, "", "written", null, problems),
            turn(shell, "written", "stopped", null, Response(content = "The file is written.")),
            turn(shell, "stopped", "fixed", held, clean),
            turn(shell, "fixed", "fixed", null, Response(content = "The file passes static analysis.")),
        )
    )
}

internal fun written(content: String): String =
    "cat > ${Scratch.RELATIVE} <<'$HEREDOC'\n$content$HEREDOC"

private fun turn(shell: String, from: String, to: String, carrying: String?, response: Response): Turn =
    Turn("anthropic", Match(shell, carrying), Scenario(SCENARIO, from, to), response)

private fun called(shell: String, command: String, description: String?): Response =
    Response(toolCalls = listOf(Called(shell, Arguments(command, description))))

@Serializable
internal class Script(
    val fixtures: List<Turn>
) {
    fun text(): String =
        Json.encodeToString(serializer(), this)
}

@Serializable
internal class Turn(
    val provider: String,
    val match: Match,
    val scenario: Scenario,
    val response: Response,
)

@Serializable
internal class Match(
    @SerialName("tool_schema") val toolSchema: String,
    @SerialName("body_jsonpath") val bodyJsonpath: String? = null
)

@Serializable
internal class Scenario(
    val name: String,
    @SerialName("required_state") val requiredState: String,
    @SerialName("set_state") val setState: String,
)

@Serializable
internal class Response(
    val content: String? = null,
    @SerialName("tool_calls") val toolCalls: List<Called>? = null
)

@Serializable
internal class Called(
    val name: String,
    val arguments: Arguments
)

@Serializable
internal class Arguments(
    val command: String,
    val description: String? = null
)

@Suppress("NoRawJson")
internal fun scriptedSettings(theirs: JsonObject, launcher: Path, port: Int): JsonObject? {
    val hooks =
        (theirs["hooks"] as? JsonObject)
            .orEmpty()
            .mapValues { (_, groups) -> (groups as? JsonArray).orEmpty().mapNotNull { group -> ours(group as? JsonObject, launcher, port) } }
            .filterValues { it.isNotEmpty() }
            .mapValues { JsonArray(it.value) }
    return if (hooks.isEmpty()) null else JsonObject(mapOf("hooks" to JsonObject(hooks)))
}

@Suppress("NoRawJson")
private fun ours(group: JsonObject?, launcher: Path, port: Int): JsonObject? {
    val handlers =
        (group?.get("hooks") as? JsonArray).orEmpty().mapNotNull { handler ->
            val held = handler as? JsonObject ?: return@mapNotNull null
            val command = (held["command"] as? JsonPrimitive)?.content
            val url = (held["url"] as? JsonPrimitive)?.content
            when {
                command != null && HOOK_COMMAND in command ->
                    JsonObject(held + ("command" to JsonPrimitive("$launcher$HOOK_COMMAND${command.substringAfter(HOOK_COMMAND)}")))

                url != null && url.endsWith(HOOK_URL) -> JsonObject(held + ("url" to JsonPrimitive("http://127.0.0.1:$port$HOOK_URL")))

                else -> null
            }
        }
    return if (group == null || handlers.isEmpty()) null else JsonObject(group + ("hooks" to JsonArray(handlers)))
}

internal fun scriptedEnvironment(theirs: Map<String, String>, home: Path, origin: String): Map<String, String> =
    theirs - SIGN_INS +
        mapOf(
            "CLAUDE_CONFIG_DIR" to home.toString(),
            "ANTHROPIC_BASE_URL" to origin,
            "ANTHROPIC_API_KEY" to "dummy",
            "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" to "1",
            "CLAUDE_CODE_MAX_RETRIES" to "0",
        )

internal class ScriptedModel(
    executable: Path,
    directory: Path,
    script: Script,
    private val clock: InstantSource
) : AutoCloseable {
    private val port = ServerSocket(0).use { it.localPort }
    private val process: Process

    val origin = "http://127.0.0.1:$port"

    init {
        directory.createDirectories()
        val fixtures = directory.resolve("fixtures.yaml")
        fixtures.writeText(script.text())
        val command = listOf(executable.toString(), "--fixtures", fixtures.toString(), "--port", port.toString(), "--verbose", "--diagnostics")
        process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(directory.resolve(LOG).toFile()).start()
        if (!healthy()) {
            close()
            throw refusal("$executable did not answer on $origin: see ${directory.resolve(LOG)}")
        }
    }

    private fun healthy(): Boolean {
        val client = HttpClient.newHttpClient()
        val request = HttpRequest.newBuilder(URI.create("$origin/health")).timeout(POLL).build()
        val deadline = clock.instant() + STARTS
        while (clock.instant() < deadline && process.isAlive) {
            val answered = runCatching { client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == OK }.getOrDefault(false)
            if (answered) {
                return true
            }
            Thread.sleep(POLL.toMillis())
        }
        return false
    }

    override fun close() {
        process.destroy()
        process.waitFor()
    }
}

@Suppress("NoRawJson")
internal fun scriptedHome(directory: Path, settings: JsonObject) {
    deleteTree(directory)
    directory.createDirectories()
    directory.resolve("settings.json").writeText(settings.toString())
}

internal fun installedSettings(environment: Map<String, String>, userHome: String): Path =
    Path.of(environment["CLAUDE_CONFIG_DIR"] ?: "$userHome/.claude").resolve("settings.json")

/**
 * When [home] is inside the installation, a symlink from [home] to the installation creates a directory cycle. Use a
 * wrapper for [launcher] instead.
 */
internal fun reach(home: Path, launcher: Path) {
    val reached = home.resolve(REACHED)
    reached.parent.createDirectories()
    reached.writeText("#!/bin/sh\nexec \"$launcher\" \"\$@\"\n")
    reached.toFile().setExecutable(true)
}

internal fun onPath(environment: Map<String, String>, name: String): Path? =
    environment["PATH"]
        .orEmpty()
        .split(':')
        .filter { it.isNotEmpty() }
        .map { Path.of(it).resolve(name) }
        .firstOrNull { it.isExecutable() }

internal const val CLAUDE_SHELL = "Bash"
private const val SCENARIO = "agent-session"
private const val HEREDOC = "ENTANGLER_REGRESSION"
private const val HOOK_COMMAND = " hook claude"
private const val HOOK_URL = "/hook/claude"
private const val REACHED = ".entangler/bin/entangle"
private const val LOG = "llmposter.log"
private const val OK = 200
private val SIGN_INS = setOf("ANTHROPIC_AUTH_TOKEN", "CLAUDE_CODE_USE_BEDROCK", "CLAUDE_CODE_USE_VERTEX", "CLAUDE_CODE_OAUTH_TOKEN")
private val STARTS = Duration.ofSeconds(20)
private val POLL = Duration.ofMillis(100)
