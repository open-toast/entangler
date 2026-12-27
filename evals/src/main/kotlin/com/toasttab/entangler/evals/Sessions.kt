package com.toasttab.entangler.evals

import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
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

internal fun harnessHome(directory: Path, harness: String, source: String, arm: String): Pair<String, String> {
    directory.createDirectories()
    if (harness == "claude") {
        val settings =
            claudeSettings(parsed(Path.of(source, "settings.json")).jsonObject, arm)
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

internal fun words(harness: Harness, model: String, prompt: String, repo: String, home: String): List<String> {
    if (harness.name == "claude") {
        val goal = harness.goal && prompt.codePointCount(0, prompt.length) <= GOAL_LIMIT
        return listOf(harness.command ?: "claude", "-p", if (goal) "/goal $prompt" else prompt, "--model", model, "--strict-mcp-config") +
            listOf("--allowedTools", "Bash,Read,Edit,Write,MultiEdit,Glob,Grep", "--output-format", "stream-json", "--verbose") +
            listOf("--no-session-persistence", "--max-budget-usd", harness.sessionCap)
    }
    val roots = listOf(".gradle", ".android", ".kotlin").joinToString(", ", "[", "]") { JsonPrimitive("$home/$it").toString() }
    return listOf(harness.command ?: "codex", "exec", "--json", "--ephemeral", "--skip-git-repo-check", "-s", "workspace-write", "-m", model) +
        listOf("-c", "sandbox_workspace_write.network_access=true", "-c", "sandbox_workspace_write.writable_roots=$roots") +
        listOf("-C", repo, prompt)
}

internal fun writeTranscript(file: Path, events: List<Timed>) {
    file.writeLines(
        events.map {
            buildJsonObject {
                put("at", rounded(it.at, 2))
                put("event", it.event)
            }.toString()
        }
    )
}

internal fun readTranscript(lines: List<JsonObject>): List<Timed> =
    lines.map { Timed(it.number("at") ?: 0.0, it.child("event")) }

internal fun JsonObjectBuilder.measures(seconds: Double, cost: Double?, usage: Usage) {
    put("seconds", rounded(seconds, 1))
    put("cost_usd", cost)
    putJsonObject("tokens") { usage.tokens.forEach { (kind, count) -> put(kind, count) } }
    put("turns", usage.turns)
    put("shell_commands", usage.shells)
    put("gradle_runs", usage.gradle.size)
    put("gradle_seconds", rounded(usage.gradle.sumOf { it.seconds }, 1))
}

internal fun JsonObjectBuilder.ending(ended: Ended, turns: Int) {
    put("exit", ended.exit)
    put("errors", if (ended.exit != 0) ended.errors else "")
    put("ran", turns > 0)
}

internal fun inHooks(events: List<JsonObject>): JsonObject {
    val analyses = events.flatMap { it.items("analyses") }.filterIsInstance<JsonObject>()
    return buildJsonObject {
        put("hooks", events.size)
        put("hook_seconds", rounded(events.sumOf { it.number("micros") ?: 0.0 } / MICROS, 3))
        put("analyses", analyses.size)
        put("analyses_cached", analyses.count { it.has("cached") })
        put("analysis_seconds", rounded(analyses.filterNot { it.has("cached") }.sumOf { it.number("micros") ?: 0.0 } / MICROS, 3))
        put("findings_told", events.sumOf { it.items("told").size })
        put("stops_held", events.count { it.has("blocked") })
    }
}

private val SIGN_IN = listOf("env", "apiKeyHelper", "awsAuthRefresh", "awsCredentialExport")
private val PREAMBLE = listOf("model_provider =", "model_catalog_json =", "service_tier =")
private const val GOAL_LIMIT = 8000
private const val MICROS = 1e6
