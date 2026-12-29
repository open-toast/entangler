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

package com.toasttab.entangler.cli

import com.toasttab.entangler.Home
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.harness.Command
import com.toasttab.entangler.harness.Handler
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.harness.Http
import com.toasttab.entangler.harness.Layout
import com.toasttab.entangler.harness.McpTool
import com.toasttab.entangler.harness.Moment
import com.toasttab.entangler.harness.Setup
import com.toasttab.entangler.parseCommented
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.transport.HOOK_PATH
import com.toasttab.entangler.transport.MCP_TOOL
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.useLines
import kotlin.io.path.writeText

@Suppress("NoRawJson")
internal class Install(
    private val home: Home,
    private val userHome: Path,
    private val harnesses: List<Harness>,
) {
    @OptIn(ExperimentalSerializationApi::class)
    private val pretty =
        Json {
            prettyPrint = true
            prettyPrintIndent = "  "
        }
    private val origin = "http://127.0.0.1:${home.port}"
    private val link = userHome.resolve(".entangler")

    private val ourUrl =
        Regex("http://127\\.0\\.0\\.1:\\d+" + Regex.escape(HOOK_PATH) + harnesses.joinToString("|", "(", ")") { Regex.escape(it.name) })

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

    fun install(harness: Harness): String {
        val setup = harness.setup
        val directories = homes(setup).ifEmpty { return "found no ${harness.title} settings directory in $userHome" }
        val files = directories.map { it.resolve(setup.file) }
        val before = files.map(::content)
        val written =
            directories.flatMap { directory ->
                val hooks =
                    when (setup.layout) {
                        Layout.BY_NAME -> name(directory.resolve(setup.file), harness)

                        Layout.WHOLE -> place(directory.resolve(setup.file), setup.content.orEmpty())

                        Layout.BY_EVENT ->
                            rewrite(directory.resolve(setup.file), "wrote") { kept ->
                                kept +
                                    setup.hooks
                                        .associate { it.event to group(it.matcher, handler(harness, it.handler)) }
                                        .mapValues { (event, ours) -> JsonArray(kept[event].orEmpty() + ours) }
                            }
                    }
                listOf(hooks) + listOfNotNull(setup.server?.let { register(directory.resolve(it.file), it.entry) })
            }
        return (written + listOfNotNull(setup.changed.takeIf { files.map(::content) != before })).joinToString("\n")
    }

    fun remove(): String {
        val hooks =
            harnesses.flatMap { harness ->
                homes(harness.setup).map {
                    it.resolve(harness.setup.file)
                }.filter { holdsOurs(it, harness.setup) }.map { clean(it, harness.setup) }
            }
        val servers =
            harnesses.flatMap { harness ->
                harness.setup.server?.let { server -> homes(harness.setup).mapNotNull { unregister(it.resolve(server.file)) } }.orEmpty()
            }
        if (Files.isSymbolicLink(link) && Files.readSymbolicLink(link) == home.root) {
            link.deleteIfExists()
        }
        return (hooks + servers).joinToString("\n")
    }

    fun refresh(): String {
        val installed = harnesses.filter { harness -> homes(harness.setup).any { holdsOurs(it.resolve(harness.setup.file), harness.setup) } }
        if (installed.isEmpty()) {
            return ""
        }
        return (listOfNotNull(link()) + installed.map(::install)).joinToString("\n")
    }

    private fun homes(setup: Setup): List<Path> {
        val target = userHome.resolve(setup.directory)
        if (target.parent != userHome) {
            return listOf(target).filter { it.isDirectory() }
        }
        return runCatching { userHome.listDirectoryEntries() }
            .getOrDefault(emptyList())
            .filter { it.isDirectory() && (it.name == target.name || it.name.startsWith("${target.name}-")) }
            .sorted()
    }

    private fun content(file: Path): String? =
        file.takeIf { it.exists() }?.readText()

    private fun holdsOurs(file: Path, setup: Setup): Boolean {
        if (setup.layout == Layout.WHOLE) {
            return file.exists() && marked(file, setup.content.orEmpty())
        }
        val settings = content(file)?.let(::parseObject)
        if (setup.layout == Layout.BY_NAME) {
            return settings?.containsKey(NAMED) == true
        }
        val groups = settings?.obj("hooks")?.values.orEmpty().flatMap { (it as? JsonArray).orEmpty() }
        return groups.any { group -> (group as? JsonObject)?.list("hooks").orEmpty().any(::ours) }
    }

    private fun clean(file: Path, setup: Setup): String {
        val result =
            when (setup.layout) {
                Layout.BY_NAME -> name(file, null)

                Layout.BY_EVENT -> rewrite(file, "cleaned") { hooks -> hooks }

                Layout.WHOLE -> {
                    file.deleteIfExists()
                    "cleaned $file"
                }
            }
        if (setup.owned && content(file)?.let(::parseObject)?.isEmpty() == true) {
            file.deleteIfExists()
        }
        return result
    }

    private fun name(file: Path, harness: Harness?): String {
        val settings =
            if (file.exists()) {
                parseObject(file.readText()) ?: return unread(file)
            } else {
                JsonObject(emptyMap())
            }
        val ours =
            harness?.setup?.hooks?.associate { hook ->
                val handler = handler(harness, hook.handler)
                hook.event to
                    if (hook.moment in TOOL_MOMENTS) {
                        group(hook.matcher ?: EVERY_TOOL, handler)
                    } else {
                        JsonArray(listOf(HANDLERS.encodeToJsonElement(handler)))
                    }
            }
        val result = if (ours == null) settings - NAMED else settings + (NAMED to JsonObject(ours))
        file.parent.createDirectories()
        file.writeText(pretty.encodeToString(JsonObject.serializer(), JsonObject(result)) + "\n")
        return "${if (ours == null) "cleaned" else "wrote"} $file"
    }

    private fun place(file: Path, content: String): String {
        if (file.exists() && !marked(file, content)) {
            return "left $file alone: this tool did not write it. Move it away to install"
        }
        file.parent.createDirectories()
        file.writeText(content)
        return "wrote $file"
    }

    private fun marked(file: Path, content: String): Boolean =
        file.useLines { it.firstOrNull() } == content.lineSequence().first()

    private fun register(file: Path, entry: String): String {
        file.writeText("${content(file)?.let(::strip).orEmpty()}$TOML_BEGIN\n$entry\n$TOML_END\n")
        return "wrote $file"
    }

    private fun unregister(file: Path): String? {
        val toml = content(file)?.takeIf { TOML_BEGIN in it } ?: return null
        val left = strip(toml)
        if (left.isBlank()) {
            file.deleteIfExists()
        } else {
            file.writeText(left)
        }
        return "cleaned $file"
    }

    private fun rewrite(file: Path, did: String, add: (Map<String, JsonArray>) -> Map<String, JsonArray>): String {
        val settings =
            if (file.exists()) {
                parseObject(file.readText()) ?: return unread(file)
            } else {
                JsonObject(emptyMap())
            }
        val kept =
            settings
                .obj("hooks")
                .orEmpty()
                .mapValues { (_, groups) ->
                    JsonArray(
                        (groups as? JsonArray).orEmpty().mapNotNull { group ->
                            val handlers = (group as? JsonObject)?.list("hooks").orEmpty().filterNot(::ours)
                            if (group !is JsonObject || handlers.isEmpty()) null else JsonObject(group + ("hooks" to JsonArray(handlers)))
                        }
                    )
                }
                .filterValues { it.isNotEmpty() }
        val hooks = add(kept)
        val result = if (hooks.isEmpty()) settings - "hooks" else settings + ("hooks" to JsonObject(hooks))
        file.parent.createDirectories()
        file.writeText(pretty.encodeToString(JsonObject.serializer(), JsonObject(result)) + "\n")
        return "$did $file"
    }

    private fun unread(file: Path): String =
        if (parseCommented(file.readText()) == null) {
            "left $file alone: it is not a JSON object"
        } else {
            "left $file alone: it has comments or trailing commas, which writing it again would lose. Add the hooks to it by hand"
        }

    private fun ours(handler: JsonElement): Boolean {
        val installed = installed(handler) ?: return false
        return installed.url?.let(ourUrl::matches) == true ||
            installed.command?.startsWith("$LAUNCHER hook ") == true ||
            installed.server == "entangler"
    }

    private fun installed(handler: JsonElement): Installed? =
        try {
            HANDLERS.decodeFromJsonElement<Installed>(handler)
        } catch (_: SerializationException) {
            null
        }

    private fun group(matcher: String?, handler: Installed): JsonArray =
        JsonArray(listOf(HANDLERS.encodeToJsonElement(Group(matcher, listOf(handler)))))

    private fun handler(harness: Harness, handler: Handler): Installed =
        when (handler) {
            is Command ->
                Installed(
                    type = "command",
                    command = listOfNotNull(LAUNCHER, "hook", harness.name, handler.directory).joinToString(" "),
                    timeout = handler.timeout,
                )

            is Http -> Installed(type = "http", url = "$origin$HOOK_PATH${harness.name}", timeout = handler.timeout)

            is McpTool -> {
                val tool =
                    Installed(
                        type = "mcp_tool",
                        server = "entangler",
                        tool = MCP_TOOL,
                        input = mapOf("event" to "hook_event_name") + (listOf("session_id", "cwd") + handler.fields).associateWith { it },
                        timeout = handler.timeout,
                    )
                tool.filled()
            }
        }

    private fun strip(toml: String): String {
        val begin = toml.indexOf(TOML_BEGIN)
        val end = toml.indexOf(TOML_END)
        return if (begin < 0 || end < begin) toml else toml.substring(0, begin) + toml.substring(end + TOML_END.length).trimStart('\n')
    }
}

@Serializable
private class Group(
    val matcher: String? = null,
    val hooks: List<Installed>
)

@Serializable
private class Installed(
    val type: String? = null,
    val command: String? = null,
    val url: String? = null,
    val server: String? = null,
    val tool: String? = null,
    val input: Map<String, String>? = null,
    val timeout: Int? = null,
) {
    fun filled(): Installed =
        Installed(type, command, url, server, tool, input?.mapValues { (_, field) -> "\${$field}" }, timeout)
}

private val HANDLERS =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }
private const val LAUNCHER = "~/.entangler/bin/entangle"

private const val NAMED = "entangler"
private const val EVERY_TOOL = "*"
private val TOOL_MOMENTS = setOf(Moment.BEFORE_TOOL, Moment.AFTER_TOOL)
private const val TOML_BEGIN = "# >>> entangler"
private const val TOML_END = "# <<< entangler"
