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

package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Headless
import com.toasttab.entangler.client.Worker
import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.refusal
import com.toasttab.entangler.client.sessionOf
import com.toasttab.entangler.log.LoggedEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeLines
import kotlin.io.path.writeText

internal data class Harness(
    val name: String,
    val command: String?,
    val goal: Boolean,
    val sessionCap: String,
)

internal fun runName(task: String, harness: String, model: String, arm: String, at: Instant): String =
    "$task-$harness-${model.replace(Regex("[^A-Za-z0-9.]+"), "_")}-$arm-${at.epochSecond}"

internal fun source(harness: String, named: String?, home: String): String =
    expand(named ?: if (harness == "claude") "~/.claude" else "~/.codex", home)

@Suppress("NoRawJson")
internal fun claudeSettings(theirs: JsonObject, arm: String): JsonObject? {
    val hooks =
        theirs
            .child("hooks")
            .mapValues { (_, groups) ->
                (groups as? JsonArray).orEmpty().filter { "entangle" in it.toString() || "/hook/claude" in it.toString() }
            }
            .filterValues { it.isNotEmpty() }
            .mapValues { JsonArray(it.value) }
    if (arm == "on" && hooks.isEmpty()) {
        return null
    }
    return JsonObject(theirs.filterKeys { it in SIGN_IN } + if (arm == "on") mapOf("hooks" to JsonObject(hooks)) else emptyMap())
}

internal fun codexConfig(config: String, source: String, directory: String, arm: String): String {
    val hooks = Path.of(source, "hooks.json").toString()
    val kept = mutableListOf<String>()
    var keeping = false
    for (line in config.split("\n")) {
        if (line.startsWith("[")) {
            val section = line.trim('[', ']')
            val trusted = section.startsWith("hooks.state.\"$hooks:") || section == "hooks.state"
            keeping = section.startsWith("model_providers") || (arm == "on" && (section.startsWith("mcp_servers.entangler") || trusted))
        }
        if (keeping && !line.startsWith("#")) {
            kept.add(line.replace(hooks, Path.of(directory, "hooks.json").toString()))
        }
    }
    val preamble = config.split("\n").filter { line -> PREAMBLE.any { line.startsWith(it) } }
    val moved = preamble.map { if (it.startsWith("model_catalog_json")) it.replace(source, directory) else it }
    return moved.joinToString("\n") + "\n" + kept.filterNot { it in preamble }.joinToString("\n") + "\n"
}

@Suppress("NoRawJson")
internal fun harnessHome(directory: Path, harness: String, source: String, arm: String): Pair<String, String> {
    directory.createDirectories()
    if (harness == "claude") {
        val settings =
            claudeSettings(Json.parseToJsonElement(Path.of(source, "settings.json").readText()).jsonObject, arm)
                ?: throw refusal("$source has no entangler hooks: install entangler first")
        directory.resolve("settings.json").writeText(settings.toString())
        return "CLAUDE_CONFIG_DIR" to directory.toString()
    }
    Path.of(source).listDirectoryEntries().filter { it.name == "auth.json" || it.name.startsWith("model_catalog") }.forEach {
        Files.copy(it, directory.resolve(it.name))
    }
    if (arm == "on") {
        Files.copy(Path.of(source, "hooks.json"), directory.resolve("hooks.json"))
    }
    directory.resolve("config.toml").writeText(codexConfig(Path.of(source, "config.toml").readText(), source, directory.toString(), arm))
    return "CODEX_HOME" to directory.toString()
}

internal fun words(harness: Harness, model: String, prompt: String, repo: String, home: String, tools: String, sandbox: String): List<String> {
    val goal = harness.name == "claude" && harness.goal && prompt.codePointCount(0, prompt.length) <= GOAL_LIMIT
    val session =
        Headless(
            harness = harness.name,
            command = harness.command,
            model = model,
            tools = tools,
            budget = harness.sessionCap,
            sandbox = sandbox,
            directory = repo,
            writable = home.takeIf { sandbox == WORKSPACE },
        )
    return session.words(if (goal) "/goal $prompt" else prompt)
}

internal class Finished(
    val ended: Ended,
    val usage: Usage,
    val cost: Double?,
) {
    val took = "${ended.seconds.fixed(0).padStart(SECONDS_WIDTH)} s  ${dollars(cost).padStart(COST_WIDTH)}"

    val gradle = "gradle ${usage.gradle.size} runs ${rounded(usage.gradle.sumOf { it.seconds }, 1).fixed(0)} s"
}

internal fun refuseSpent(results: Path, cap: Double) {
    val spent = spent(rows(results))
    if (spent >= cap) {
        throw refusal("stopped: ${dollars(spent)} is already spent, and the cap is ${dollars(cap)}")
    }
}

internal fun attend(
    machine: Machine,
    rates: Path,
    harness: String,
    model: String,
    directory: Path,
    words: List<String>,
    repo: Path,
    environment: Map<String, String>,
    limit: Duration,
): Finished {
    val home = directory.resolve("home")
    val given = home.listDirectoryEntries().map { it.name }.toSet()
    val ended = machine.session(words, repo, environment, limit)
    if (home.listDirectoryEntries().map { it.name }.toSet() == given) {
        throw refusal(UNTOUCHED)
    }
    writeTranscript(directory.resolve("transcript.jsonl"), ended.events)
    val usage = usage(harness, ended.events)
    return Finished(ended, usage, priced(model, usage.tokens, usage.cost, rates(rates)))
}

internal fun writeTranscript(file: Path, events: List<Timed>) {
    file.writeLines(events.map { line(it.copy(at = rounded(it.at, 2))) })
}

internal fun readTranscript(file: Path): List<Timed> =
    rows(file)

internal fun hookEvents(places: Places, events: List<Timed>): List<LoggedEvent> =
    sessionOf(events.map { it.event })?.let { Worker(places.installed).eventsOf(it) }.orEmpty()

internal fun inHooks(events: List<LoggedEvent>): InHooks {
    val analyses = events.flatMap { it.analyses }
    return InHooks(
        hooks = events.size,
        hookSeconds = rounded(events.sumOf { it.micros } / MICROS, 3),
        analyses = analyses.size,
        analysesCached = analyses.count { it.cached },
        analysisSeconds = rounded(analyses.filterNot { it.cached }.sumOf { it.micros } / MICROS, 3),
        findingsTold = events.sumOf { it.told.size },
        stopsHeld = events.count { it.blocked },
    )
}

internal const val TOOLS = "Bash,Read,Edit,Write,MultiEdit,Glob,Grep"

internal const val WORKSPACE = "workspace-write"

private const val UNTOUCHED =
    "the harness left the home it was given untouched, so it ran in another: name its own executable as the stream's command"

internal const val DEFAULT_CAP = 1000.0
private const val SECONDS_WIDTH = 6
private const val COST_WIDTH = 8
private val SIGN_IN = listOf("env", "apiKeyHelper", "awsAuthRefresh", "awsCredentialExport")
private val PREAMBLE = listOf("model_provider =", "model_catalog_json =", "service_tier =")
private const val GOAL_LIMIT = 8000
private const val MICROS = 1e6
