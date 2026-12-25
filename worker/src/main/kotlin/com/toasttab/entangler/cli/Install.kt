package com.toasttab.entangler.cli

import com.toasttab.entangler.Home
import com.toasttab.entangler.list
import com.toasttab.entangler.obj
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.str
import com.toasttab.entangler.transport.CLAUDE_HOOK
import com.toasttab.entangler.transport.MCP_TOOL
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Install(
    private val home: Home,
    port: Int,
    private val userHome: Path
) {
    @OptIn(ExperimentalSerializationApi::class)
    private val pretty =
        Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }
    private val url = "http://127.0.0.1:$port$CLAUDE_HOOK"
    private val link = userHome.resolve(".entangler")

    fun link(): String? {
        if (Files.isSymbolicLink(link)) {
            if (Files.readSymbolicLink(link) == home.root) {
                return null
            }
            link.deleteIfExists()
        } else if (link.exists()) {
            return if (link.toRealPath() == home.root.toRealPath()) null else "$link is in the way: it is not a link to an installation"
        }
        Files.createSymbolicLink(link, home.root)
        return null
    }

    fun claude(): String {
        val files = homes(CLAUDE).map { it.resolve(CLAUDE_SETTINGS) }.ifEmpty { return "found no Claude Code settings directory in $userHome" }
        val before = files.map(::content)
        val written =
            files.map { file ->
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
            }
        return (written + listOfNotNull(CLAUDE_READY.takeIf { files.map(::content) != before })).joinToString("\n")
    }

    /**
     * Use the launcher for session start because Codex hasn't connected to the MCP server yet.
     */
    fun codex(): String {
        val directories = homes(CODEX).ifEmpty { return "found no Codex settings directory in $userHome" }
        val files = directories.map { it.resolve(CODEX_HOOKS) }
        val before = files.map(::content)
        val written =
            directories.flatMap { directory ->
                val hooks =
                    rewrite(directory.resolve(CODEX_HOOKS)) { hooks ->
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
                val config = directory.resolve(CODEX_CONFIG)
                config.writeText("${content(config)?.let(::strip).orEmpty()}$TOML_BEGIN\n$CODEX_SERVER\n$TOML_END\n")
                listOf(hooks, "wrote $config")
            }
        return (written + listOfNotNull(CODEX_TRUST.takeIf { files.map(::content) != before })).joinToString("\n")
    }

    fun remove(): String {
        val hooks =
            homes(CLAUDE).map { it.resolve(CLAUDE_SETTINGS) }.filter(::holdsOurs).map { clean(it, discard = false) } +
                homes(CODEX).map { it.resolve(CODEX_HOOKS) }.filter(::holdsOurs).map { clean(it, discard = true) }
        val servers = homes(CODEX).map { it.resolve(CODEX_CONFIG) }.mapNotNull(::cleanServer)
        if (Files.isSymbolicLink(link) && Files.readSymbolicLink(link) == home.root) {
            link.deleteIfExists()
        }
        return (hooks + servers).joinToString("\n")
    }

    fun refresh(): String {
        val claude = homes(CLAUDE).any { holdsOurs(it.resolve(CLAUDE_SETTINGS)) }
        val codex = homes(CODEX).any { holdsOurs(it.resolve(CODEX_HOOKS)) }
        if (!claude && !codex) {
            return ""
        }
        return listOfNotNull(link(), if (claude) claude() else null, if (codex) codex() else null).joinToString("\n")
    }

    private fun homes(name: String): List<Path> =
        runCatching { userHome.listDirectoryEntries() }.getOrDefault(emptyList())
            .filter { it.isDirectory() && (it.name == name || it.name.startsWith("$name-")) }.sorted()

    private fun content(file: Path): String? =
        file.takeIf { it.exists() }?.readText()

    private fun holdsOurs(file: Path): Boolean {
        val groups = content(file)?.let(::parseObject)?.obj("hooks")?.values.orEmpty().flatMap { (it as? JsonArray).orEmpty() }
        return groups.any { group -> (group as? JsonObject)?.list("hooks").orEmpty().any(::ours) }
    }

    private fun clean(file: Path, discard: Boolean): String {
        val result = rewrite(file) { hooks -> hooks }
        if (discard && content(file)?.let(::parseObject)?.isEmpty() == true) {
            file.deleteIfExists()
        }
        return result.replaceFirst("wrote", "cleaned")
    }

    private fun cleanServer(file: Path): String? {
        val toml = content(file)?.takeIf { TOML_BEGIN in it } ?: return null
        val left = strip(toml)
        if (left.isBlank()) {
            file.deleteIfExists()
        } else {
            file.writeText(left)
        }
        return "cleaned $file"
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
        return fields.str("url")?.let(OUR_URL::matches) == true || fields.str("command")?.startsWith("$LAUNCHER hook ") == true ||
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
            put("command", "$LAUNCHER hook $harness")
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

private val OUR_URL = Regex("http://127\\.0\\.0\\.1:\\d+" + Regex.escape(CLAUDE_HOOK))
private const val CLAUDE = ".claude"
private const val CLAUDE_SETTINGS = "settings.json"
private const val CODEX = ".codex"
private const val CODEX_HOOKS = "hooks.json"
private const val CODEX_CONFIG = "config.toml"
private const val LAUNCHER = "~/.entangler/bin/entangle"
private const val CODEX_SERVER = "[mcp_servers.entangler]\ncommand = \"/bin/sh\"\nargs = [\"-c\", \"exec ~/.entangler/bin/entangle-mcp\"]"
private const val CLAUDE_READY = "Claude Code: no additional setup. Open sessions pick the hooks up too."
private const val CODEX_TRUST =
    "Codex: the hooks stay off until you trust them. Choose \"Trust all and continue\" when Codex next opens, in each Codex " +
        "home you use."
private const val TOML_BEGIN = "# >>> entangler"
private const val TOML_END = "# <<< entangler"
