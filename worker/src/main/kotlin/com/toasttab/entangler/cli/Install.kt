package com.toasttab.entangler.cli

import com.toasttab.entangler.Home
import com.toasttab.entangler.list
import com.toasttab.entangler.obj
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.str
import com.toasttab.entangler.transport.MCP_TOOL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Install(
    private val home: Home,
    private val port: Int,
    private val token: String
) {
    private val pretty = Json { prettyPrint = true }
    private val url = "http://127.0.0.1:$port/hook/claude/$token"

    fun claude(root: Path): String {
        val file = root.resolve(".claude/settings.local.json")
        val before = file.takeIf { it.exists() }?.readText()
        val hooks =
            rewrite(file) { hooks ->
                hooks +
                    mapOf(
                        "SessionStart" to group(null, command("claude", 15)),
                        "UserPromptSubmit" to group(null, command("claude", 15)),
                        "PreToolUse" to group("Edit|Write|MultiEdit|Bash", http(30)),
                        "PostToolUse" to group(null, http(5)),
                        "Stop" to group(null, http(60)),
                    ).mapValues { (event, ours) -> JsonArray(hooks[event].orEmpty() + ours) }
            }
        return listOfNotNull(hooks, CLAUDE_READY.takeIf { file.exists() && file.readText() != before }).joinToString("\n")
    }

    /**
     * Use the launcher for session start because Codex hasn't connected to the MCP server yet.
     */
    fun codex(root: Path, worktrees: List<Path>): String {
        val file = root.resolve(".codex/hooks.json")
        val before = file.takeIf { it.exists() }?.readText()
        val hooks =
            rewrite(file) { hooks ->
                hooks +
                    mapOf(
                        "SessionStart" to group(null, command("codex", 15)),
                        "UserPromptSubmit" to group(null, mcp(10, "prompt", "turn_id")),
                        "PreToolUse" to group("Bash|apply_patch", mcp(30, "tool_name", "tool_input", "tool_use_id", "turn_id")),
                        "PostToolUse" to group(
                            "Bash|apply_patch",
                            mcp(10, "tool_name", "tool_input", "tool_response", "tool_use_id", "turn_id")
                        ),
                        "Stop" to group(null, mcp(60, "stop_hook_active", "turn_id")),
                    ).mapValues { (event, ours) -> JsonArray(hooks[event].orEmpty() + ours) }
            }
        val servers =
            worktrees.map { worktree ->
                val file = worktree.resolve(".codex/config.toml")
                val existing = if (file.exists()) strip(file.readText()) else ""
                file.parent.createDirectories()
                file.writeText("$existing$TOML_BEGIN\n[mcp_servers.entangler]\ncommand = \"${home.mcpLauncher}\"\n$TOML_END\n")
                "wrote $file"
            }
        val trust = CODEX_TRUST.format(root).takeIf { file.exists() && file.readText() != before }
        return (listOf(hooks) + servers + listOfNotNull(trust)).joinToString("\n")
    }

    fun remove(root: Path, worktrees: List<Path>): String {
        val files = listOf(root.resolve(".claude/settings.local.json"), root.resolve(".codex/hooks.json")).filter {
            it.exists()
        }.map { rewrite(it) { hooks -> hooks } }
        val servers =
            worktrees.map { it.resolve(".codex/config.toml") }.filter { it.exists() }.map { file ->
                file.writeText(strip(file.readText()))
                "cleaned $file"
            }
        return (files + servers).joinToString("\n")
    }

    fun refresh(root: Path, worktrees: List<Path>): String =
        listOfNotNull(
            root.resolve(".claude/settings.local.json").takeIf(::holdsOurs)?.let { claude(root) },
            root.resolve(".codex/hooks.json").takeIf(::holdsOurs)?.let { codex(root, worktrees) },
        ).joinToString("\n")

    private fun holdsOurs(file: Path): Boolean {
        val groups = file.takeIf {
            it.exists()
        }?.let { parseObject(it.readText()) }?.obj("hooks")?.values.orEmpty().flatMap { (it as? JsonArray).orEmpty() }
        return groups.any { group -> (group as? JsonObject)?.list("hooks").orEmpty().any(::ours) }
    }

    private fun rewrite(file: Path, add: (Map<String, JsonArray>) -> Map<String, JsonArray>): String {
        val settings = if (file.exists()) {
            parseObject(
                file.readText()
            ) ?: return "left $file alone: it is not a JSON object"
        } else {
            JsonObject(emptyMap())
        }
        val kept =
            settings.obj("hooks").orEmpty().mapValues { (_, groups) ->
                JsonArray(
                    (groups as? JsonArray).orEmpty().mapNotNull { group ->
                        val handlers = (group as? JsonObject)?.list("hooks").orEmpty().filterNot(::ours)
                        if (group !is JsonObject || handlers.isEmpty()) null else JsonObject(group + ("hooks" to JsonArray(handlers)))
                    }
                )
            }.filterValues { it.isNotEmpty() }
        val hooks = add(kept).filterValues { it.isNotEmpty() }
        val result = if (hooks.isEmpty()) settings - "hooks" else settings + ("hooks" to JsonObject(hooks))
        file.parent.createDirectories()
        file.writeText(pretty.encodeToString(JsonObject.serializer(), JsonObject(result)) + "\n")
        return "wrote $file"
    }

    private fun ours(handler: JsonElement): Boolean {
        val fields = handler as? JsonObject ?: return false
        return fields.str("url")?.contains("/hook/claude/") == true || fields.str("command")?.startsWith(home.launcher.toString()) == true ||
            fields.str("server") == "entangler"
    }

    private fun group(matcher: String?, handler: JsonObject): JsonArray =
        buildJsonArray {
            add(
                buildJsonObject {
                    if (matcher != null) {
                        put("matcher", matcher)
                    }
                    put("hooks", buildJsonArray { add(handler) })
                }
            )
        }

    private fun http(timeout: Int): JsonObject =
        buildJsonObject {
            put("type", "http")
            put("url", url)
            put("timeout", timeout)
        }

    private fun command(harness: String, timeout: Int): JsonObject =
        buildJsonObject {
            put("type", "command")
            put("command", "${home.launcher} hook $harness")
            put("timeout", timeout)
        }

    private fun mcp(timeout: Int, vararg fields: String): JsonObject =
        buildJsonObject {
            put("type", "mcp_tool")
            put("server", "entangler")
            put("tool", MCP_TOOL)
            putJsonObject("input") {
                put("event", "\${hook_event_name}")
                (listOf("session_id", "cwd") + fields).forEach { put(it, "\${$it}") }
            }
            put("timeout", timeout)
        }

    private fun strip(toml: String): String {
        val begin = toml.indexOf(TOML_BEGIN)
        val end = toml.indexOf(TOML_END)
        return if (begin < 0 || end < begin) toml else toml.substring(0, begin) + toml.substring(end + TOML_END.length).trimStart('\n')
    }
}

private const val CLAUDE_READY = "Claude Code: no further setup. Its sessions take these hooks up, ones already running included."
private const val CODEX_TRUST =
    "Codex: trust these hooks when Codex next opens in %s, with \"Trust all and continue\". Codex leaves them off until you do. " +
        "Trust is kept per Codex home, so answer in each one you launch Codex with."
private const val TOML_BEGIN = "# >>> entangler"
private const val TOML_END = "# <<< entangler"
