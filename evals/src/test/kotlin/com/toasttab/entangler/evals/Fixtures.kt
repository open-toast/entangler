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

import com.toasttab.entangler.client.Installation
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.objects
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.Collections
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.useLines
import kotlin.io.path.writeText

internal const val SETTINGS =
    """{"env": {"A": "1"}, "apiKeyHelper": "helper", "model": "x", "permissions": {}, "hooks": {"PreToolUse": [{"matcher": "Bash", "hooks": [{"type": "command", "command": "/x/bin/entangle hook claude"}]}, {"hooks": [{"type": "command", "command": "other"}]}], "Stop": [{"hooks": [{"type": "http", "url": "http://127.0.0.1:1/hook/claude"}]}], "Notification": [{"hooks": [{"type": "command", "command": "say"}]}]}}"""

internal const val CLAUDE_EVENTS =
    """[[1.0, {"type": "assistant", "message": {"content": [{"type": "text", "text": "x"}, {"type": "tool_use", "name": "Bash", "id": "a", "input": {"command": "./gradlew check"}}]}}], [2.0, {"type": "assistant", "message": {"content": [{"type": "tool_use", "name": "Read", "id": "r", "input": {}}, {"type": "tool_use", "name": "Bash", "id": "b", "input": {"command": "ls", "run_in_background": true}}]}}], [2.5, {"type": "user", "message": {"content": [{"type": "tool_result", "tool_use_id": "b"}]}}], [4.25, {"type": "user", "message": {"content": [{"type": "tool_result", "tool_use_id": "a"}, {"type": "tool_result", "tool_use_id": "r"}]}}], [5.0, {"type": "user", "message": {"content": "plain"}}], [9.0, {"type": "system", "subtype": "task_notification", "tool_use_id": "b"}], [9.5, {"type": "assistant", "message": {"content": [{"type": "tool_use", "name": "Bash", "id": "c", "input": {"command": "cd app && ../gradlew test"}}]}}], [10.0, {"type": "result", "session_id": "s", "total_cost_usd": 1.25, "num_turns": 7, "modelUsage": {"big": {"inputTokens": 5, "cacheReadInputTokens": 7, "cacheCreationInputTokens": 11, "outputTokens": 13}, "small": {"inputTokens": 1, "outputTokens": 2}}}]]"""

internal const val CODEX_EVENTS =
    """[[0.0, {"type": "thread.started", "thread_id": "th"}], [1.0, {"type": "item.started", "item": {"id": "1", "type": "command_execution", "command": "./gradlew :core:test"}}], [1.5, {"type": "item.started", "item": {"id": "2", "type": "reasoning"}}], [3.5, {"type": "item.completed", "item": {"id": "1"}}], [3.6, {"type": "item.completed", "item": {"id": "2"}}], [4.0, {"type": "turn.completed", "usage": {"input_tokens": 1000, "cached_input_tokens": 400, "output_tokens": 50}}], [5.0, {"type": "item.started", "item": {"id": "3", "type": "command_execution", "command": "git status"}}], [5.5, {"type": "item.completed", "item": {"id": "3"}}], [6.0, {"type": "turn.completed", "usage": {"input_tokens": 2000, "cached_input_tokens": 1500, "output_tokens": 70}}]]"""

internal const val RATES = """{"openai.gpt-6.1-sol": {"input": 2.0, "cached_input": 0.1, "output": 10.0}, "small": {"input": 0.1}}"""

@Suppress("NoRawJson")
internal fun json(text: String): JsonObject =
    Json.parseToJsonElement(text).jsonObject

@Suppress("NoRawJson")
internal fun events(text: String): List<Timed> =
    Json.parseToJsonElement(text).let { it as JsonArray }.map { pair ->
        val (at, event) = pair as JsonArray
        Timed(at.toString().toDouble(), event.jsonObject)
    }

internal fun Path.file(name: String, content: String): Path =
    resolve(name).also { it.parent.createDirectories() }.also { it.writeText(content) }

private fun installation(at: Path, home: Path): Installation =
    Installation(at, home.resolve("run/worker.sock"), home.resolve("logs/events.jsonl"), 47912)

internal fun places(home: Path): Places {
    val checkout = home.resolve("checkout")
    checkout.file("evals/rates.json", RATES)
    home.file(".claude/settings.json", SETTINGS)
    return Places({ installation(home.resolve(".entangler"), home) }) { installation(checkout, home) }
}

internal fun project(directory: Path, more: String): ProjectFile {
    directory.file(
        "tasks.json",
        """
        [{"id": "a", "level": "easy", "kind": "k", "modules": [":m", ":n"], "compile": [":c"], "prompt": "Do A.", "tests": ["src/test"],
          "must_match": [["src", "val x"]], "must_not_match": [["src/main/A.kt", "rx"]], "must_be_gone": ["gone.txt"]},
         {"id": "b", "level": "heavy", "modules": [], "prompt": "Do B."}]
        """
    )
    listOf("one", "two").forEach { directory.resolve(it).createDirectories() }
    val file =
        directory.file(
            "project.json",
            """
            {"base": "abc", "tasks": "tasks.json", "closing": "Close.", "checks": {"unit_tests": "{module}:test", "lint": "{module}:lint"},
             "dependency_cache": "gradle/ro",
             "streams": [{"name": "one", "harness": "claude", "model": "claude-m", "worktree": "$directory/one", "gradle_home": "gradle/home-1"},
                         {"name": "two", "harness": "codex", "model": "openai.gpt-6.1-sol", "worktree": "$directory/two", "command": "/opt/codex"}]
             $more}
            """
        )
    return ProjectFile(file, directory.toString())
}

internal data class Started(
    val words: List<String>,
    val directory: Path,
    val environment: Map<String, String>,
    val limit: Duration,
)

internal data class Fed(
    val command: List<String>,
    val directory: Path,
    val environment: Map<String, String>,
    val input: String,
    val limit: Duration,
)

internal class FakeMachine(
    override val home: String
) : Machine {
    override val environment = mapOf("HOME" to home, "GH_TOKEN" to "secret")
    override val own = "100"
    val ran: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
    val fed: MutableList<Fed> = Collections.synchronizedList(mutableListOf())
    var reply: (Fed) -> Ran = { Ran(0, "", "") }
    val timed = mutableListOf<List<String>>()
    val sessions = mutableListOf<Started>()
    val started = mutableListOf<List<String>>()
    val pauses = mutableListOf<Duration>()
    var answer: (List<String>) -> Ran = { Ran(0, "", "") }
    var outcome: (List<String>) -> Outcome = { Outcome(0, "", 1.0) }
    var ended = Ended(emptyList(), 2.0, 0, "")
    var touches = true
    var tick = 0L
    private var asked = 0L
    var exits: (List<String>) -> Int = { 0 }

    override fun now(): Instant =
        Instant.ofEpochSecond(NOW + tick * asked++)

    override fun load(): Double =
        LOAD

    override fun pause(time: Duration) {
        pauses.add(time)
    }

    override fun run(command: List<String>, directory: Path?): Ran {
        ran.add(command)
        return answer(command)
    }

    override fun timed(command: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Outcome {
        timed.add(command)
        return outcome(command)
    }

    override fun fed(command: List<String>, directory: Path, environment: Map<String, String>, input: String, limit: Duration): Ran {
        val asked = Fed(command, directory, environment, input, limit)
        fed.add(asked)
        return reply(asked)
    }

    override fun session(words: List<String>, directory: Path, environment: Map<String, String>, limit: Duration): Ended {
        sessions.add(Started(words, directory, environment, limit))
        if (touches) {
            listOf("CLAUDE_CONFIG_DIR", "CODEX_HOME").mapNotNull { environment[it] }.forEach { Path.of(it, "touched").writeText("") }
        }
        return ended
    }

    override fun again(arguments: List<String>, log: Path): () -> Int {
        started.add(arguments)
        return { exits(arguments) }
    }

    override fun every(period: Duration, action: () -> Unit): AutoCloseable {
        action()
        return AutoCloseable {}
    }
}

internal const val NOW = 1766000000L
private const val LOAD = 2.5

@Suppress("NoRawJson")
internal inline fun <reified T> written(row: T): JsonObject =
    Json.parseToJsonElement(line(row)).jsonObject

@Suppress("NoRawJson")
internal fun records(file: Path): List<JsonObject> =
    if (file.exists()) file.useLines { objects(it) } else emptyList()
