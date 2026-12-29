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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.hookEvent
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.orFail
import com.toasttab.entangler.client.tableLines
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.log.LoggedEvent
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Hooks(
    private val client: Client
) : CliktCommand(name = "hooks") {
    private val worktree by argument(help = "A worktree with no changes of its own").path()
    private val harness by option(help = "The harness whose hooks to send").choice("claude", "codex").default("claude")
    private val rounds by option(help = "Sessions to measure").int().default(12)
    private val skip by option(help = "Sessions before the measured ones, by default one for each file").int()
    private val thinkMs by option(help = "The pause before each event").int().default(2000)
    private val files by filesOption()

    override fun help(context: Context): String =
        """
        What each hook costs as a harness sees it: the wall time of every event in a session that reads and edits one file.

        Each round is a new session on the next file of the list. Events travel as the installed hooks of the harness send them.
        For Claude Code that is the launcher for the session start and the prompt, which starts a process in a shell, and the
        worker's HTTP endpoint for the rest. For Codex it is the launcher in a login shell for the session start and one MCP
        connection for the rest. Each event has a pause before it, as an agent has, except the one after an edit, which follows
        the edit at once.

        The edit is real: the file gets a trailing comment and is put back when the round ends, so use a worktree with no changes
        of its own. The sessions before the measured ones are left out: one for each file unless --skip says otherwise, so that
        the worker has seen every module before a measured session comes to it. The first time, it reads the module's classpath
        and builds its compiler sessions, which --skip 1 on a worker that was just started measures.

        A Claude Code session ends twice: once after a shell command, when the worker has already looked through the checkout,
        and once after a tool call that could have changed a file unseen, when it looks again. Codex sends no event after such a
        call, so the worker looks at every end of a Codex session's turn.

        The second table is the same events, with the same pauses, in a directory that is no checkout, so the worker has nothing
        to do: what the transport alone costs.
        """.trimIndent()

    override fun run() {
        val root = worktree.toRealPath()
        val edited = client.sources(files, root)
        client.requireTelling()
        val think = Duration.ofMillis(thinkMs.toLong())
        (if (harness == "claude") Claude(client) else Codex(client, System.getenv("SHELL") ?: "/bin/zsh")).use { sender ->
            for (quiet in listOf(false, true)) {
                val skipped = if (quiet) 1 else skip ?: edited.size
                val sessions =
                    List(skipped + rounds) { number ->
                        val path = if (quiet) null else edited[number % edited.size]
                        session(sender, if (quiet) "/" else root.toString(), path, think, client.time)
                    }
                val runs = sessions.drop(skipped)
                val spent = insideWorker(client.eventsOf, runs.map { it.id }.toSet())
                hookTable(if (quiet) "Hook with nothing to do" else "Hook", sender.name, runs, spent).forEach { echo(it) }
            }
        }
    }
}

internal interface Harness : AutoCloseable {
    val name: String

    val reads: Boolean

    val everyCall: Boolean

    fun opening(event: HookPayload): Double

    fun prompt(event: HookPayload): Double

    fun tool(event: HookPayload): Double

    fun edit(path: String, content: String?): ToolUse
}

internal class Claude(
    private val client: Client
) : Harness {
    override val name = "claude"
    override val reads = true
    override val everyCall = true

    override fun opening(event: HookPayload): Double {
        val command = listOf("/bin/sh", "-c", "${client.installation.launcher} hook claude")
        return client.time.timed { client.run(command, input = event.print()).orFail(command) }.first
    }

    override fun prompt(event: HookPayload): Double =
        opening(event)

    override fun tool(event: HookPayload): Double =
        client.post(event)

    override fun edit(path: String, content: String?): ToolUse =
        toolUse("Write", WriteInput(path, content))

    override fun close() =
        Unit
}

internal class Codex(
    private val client: Client,
    private val shell: String,
) : Harness {
    private val server = client.connect(listOf(client.installation.home.resolve("bin/entangle-mcp").toString()))
    private var calls = 0

    override val name = "codex"
    override val reads = false
    override val everyCall = false

    init {
        call("initialize", Initialize.serializer(), Initialize("2025-03-26", emptyMap(), ClientInfo("bench", "0")))
    }

    private fun <T> call(method: String, shape: KSerializer<T>, params: T) {
        calls++
        val request = Json.encodeToString(Request.serializer(shape), Request("2.0", calls, method, params))
        val reply = server.exchange(request)
        check(runCatching { REPLIES.decodeFromString(Reply.serializer(), reply) }.isSuccess) { "the MCP server answered $reply" }
    }

    override fun opening(event: HookPayload): Double {
        val command = listOf(shell, "-lc", "${client.installation.launcher} hook codex")
        return client.time.timed { client.run(command, input = event.print()).orFail(command) }.first
    }

    override fun prompt(event: HookPayload): Double =
        tool(event)

    override fun tool(event: HookPayload): Double {
        val arguments = event.copy(hookEventName = null, event = event.hookEventName)
        val params = ToolCall("static_analysis", arguments)
        return client.time.timed { call("tools/call", ToolCall.serializer(), params) }.first
    }

    override fun edit(path: String, content: String?): ToolUse =
        toolUse("apply_patch", PatchInput("*** Begin Patch\n*** Update File: $path\n@@\n+// bench\n*** End Patch"))

    override fun close() =
        server.close()
}

internal class Step(
    val name: String,
    val send: (HookPayload) -> Double,
    val event: HookPayload,
    val paused: Boolean = true,
)

internal data class Played(
    val id: String,
    val measured: List<Pair<String, Double>>,
)

internal fun steps(harness: Harness, session: String, cwd: String, path: String, content: String?): List<Step> {
    fun event(name: String, use: ToolUse? = null): HookPayload =
        hookEvent(session, cwd, name).copy(toolName = use?.name, toolInput = use?.input)

    fun shell(name: String, command: String): HookPayload =
        hookEvent(session, cwd, name, command)

    val change = harness.edit(path, content)
    val read = toolUse("Read", ReadInput(path))
    val search = toolUse("Grep", GrepInput("bench"))
    return listOfNotNull(
        Step("Session start", harness::opening, event("SessionStart")),
        Step("Prompt", harness::prompt, event("UserPromptSubmit")),
        Step("Read", harness::tool, event("PostToolUse", read)).takeIf { harness.reads },
        Step("Before an edit", harness::tool, event("PreToolUse", change)),
        Step("After an edit", harness::tool, event("PostToolUse", change), paused = false),
        Step("Before a shell command", harness::tool, shell("PreToolUse", LOOK)),
        Step("After a shell command", harness::tool, shell("PostToolUse", LOOK)),
        Step("Before a shell command that runs Gradle's analyzer tasks", harness::tool, shell("PreToolUse", ANALYZER_TASKS)),
        Step("Stop", harness::tool, event("Stop")),
        Step("After a tool call the worker cannot follow", harness::tool, event("PostToolUse", search)).takeIf { harness.everyCall },
        Step("Stop after such a call", harness::tool, event("Stop")).takeIf { harness.everyCall },
    )
}

internal fun session(harness: Harness, cwd: String, path: Path?, think: Duration, time: Time): Played {
    val id = "bench-" + UUID.randomUUID().toString().replace("-", "")
    val original = path?.readText()
    val edited = original?.let { "$it\n// hooks ${ProcessHandle.current().pid()} ${id.takeLast(SESSION_SHOWN)}\n" }
    val measured = mutableListOf<Pair<String, Double>>()
    try {
        for (step in steps(harness, id, cwd, (path ?: NOWHERE).toString(), edited)) {
            if (step.paused) {
                time.pause(think)
            } else if (path != null && edited != null) {
                path.writeText(edited)
            }
            measured += step.name to step.send(step.event)
        }
    } finally {
        if (path != null && original != null) {
            path.writeText(original)
        }
    }
    return Played(id, measured)
}

internal fun insideWorker(eventsOf: (String) -> List<LoggedEvent>, sessions: Set<String>): Map<String, List<Double>> =
    sessions
        .associateWith { id -> eventsOf(id).map { it.micros / MICROS_PER_MILLI } }
        .filterValues { it.isNotEmpty() }

internal fun hookTable(title: String, harness: String, runs: List<Played>, spent: Map<String, List<Double>>): List<String> {
    val rows = linkedMapOf<String, MutableList<Double>>()
    val worker = mutableMapOf<String, MutableList<Double>>()
    for (run in runs) {
        run.measured.forEachIndexed { index, (step, millis) ->
            rows.getOrPut(step) { mutableListOf() } += millis
            worker.getOrPut(step) { mutableListOf() } += spent[run.id].orEmpty().getOrElse(index) { 0.0 }
        }
    }
    return tableLines(
        listOf("$title, $harness", "Response time (p50 / p90)", "Inside the worker (p50)"),
        rows.map { (name, values) -> listOf(name, "${spread(values, 1)} ms", "${median(worker.getValue(name)).fixed(1)} ms") },
    ) + ""
}

private const val ANALYZER_TASKS = "./gradlew spotlessCheck detekt"
private const val LOOK = "git status --short"
private const val SESSION_SHOWN = 8
private val NOWHERE = Path.of("/nowhere/A.kt")

internal class ToolUse(
    val name: String,
    val input: JsonElement
)

private inline fun <reified T> toolUse(name: String, input: T): ToolUse =
    ToolUse(name, Json.encodeToJsonElement(serializer<T>(), input))

@Serializable
private class WriteInput(
    @SerialName("file_path") val path: String,
    val content: String?
)

@Serializable
private class ReadInput(
    @SerialName("file_path") val path: String
)

@Serializable
private class GrepInput(
    val pattern: String
)

@Serializable
private class PatchInput(
    val command: String
)

@Serializable
private class Request<T>(
    val jsonrpc: String,
    val id: Int,
    val method: String,
    val params: T
)

@Serializable
private class Reply @SkippedByGeneratedSerializer constructor()

@Serializable
private class Initialize(
    val protocolVersion: String,
    val capabilities: Map<String, String>,
    val clientInfo: ClientInfo
)

@Serializable
private class ClientInfo(
    val name: String,
    val version: String
)

@Serializable
private class ToolCall(
    val name: String,
    val arguments: HookPayload
)

private val REPLIES =
    Json {
        ignoreUnknownKeys = true
    }
