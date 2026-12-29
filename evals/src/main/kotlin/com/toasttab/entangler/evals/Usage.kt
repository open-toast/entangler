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

import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.nio.file.Path
import kotlin.io.path.readText

internal data class Shell(
    val command: String,
    val seconds: Double,
)

internal data class Usage(
    val tokens: Map<String, Long>,
    val cost: Double?,
    val turns: Int,
    val shells: Int,
    val gradle: List<Shell>,
)

internal fun usage(harness: String, events: List<Timed>): Usage {
    val reading = if (harness == "claude") Claude() else Codex()
    events.forEach { reading.read(it.at, it.event) }
    return Usage(reading.tokens, reading.cost, reading.turns, reading.shells.size, reading.shells.filter { "gradlew" in it.command })
}

internal fun priced(model: String, tokens: Map<String, Long>, reported: Double?, rates: Map<String, Map<String, Double>>): Double? {
    val mine = rates[model].orEmpty()
    if (reported != null || mine.isEmpty()) {
        return reported
    }
    return tokens.entries.fold(0.0) { sum, (kind, count) -> sum + count * (mine[kind] ?: 0.0) } / MILLION
}

internal fun rates(file: Path): Map<String, Map<String, Double>> =
    Json.decodeFromString(file.readText())

private abstract class Reading {
    var tokens = TOKENS.associateWith { 0L }
    var cost: Double? = null
    var turns = 0
    val shells = mutableListOf<Shell>()
    private val opened = mutableMapOf<String, Opened>()

    abstract fun read(at: Double, event: JsonObject)

    fun open(id: String?, at: Double, command: String?, behind: Boolean = false) {
        opened[id.orEmpty()] = Opened(at, command.orEmpty(), behind)
    }

    fun close(id: String?, at: Double, started: Boolean = false) {
        val open = opened[id.orEmpty()]
        if (open != null && !(open.behind && started)) {
            opened.remove(id.orEmpty())
            shells.add(Shell(open.command, at - open.at))
        }
    }
}

private class Opened(
    val at: Double,
    val command: String,
    val behind: Boolean,
)

private class Claude : Reading() {
    override fun read(at: Double, event: JsonObject) {
        val said = printed<ClaudeEvent>(event) ?: return
        val blocks = said.message?.content.orEmpty()
        when (said.type) {
            "assistant" ->
                blocks.filter { it.type == "tool_use" && it.name == "Bash" }.forEach { block ->
                    val input = block.input?.let { printed<BashInput>(it) }
                    open(block.id, at, input?.command, input?.behind == true)
                }

            "user" ->
                blocks.filter { it.type == "tool_result" }.forEach { close(it.toolUse, at, started = true) }

            "system" ->
                if (said.subtype == "task_notification") {
                    close(said.toolUse, at)
                }

            "result" -> {
                val spent = said.modelUsage.values
                tokens =
                    mapOf(
                        "input" to spent.sumOf { it.input.toLong() },
                        "cached_input" to spent.sumOf { it.cacheRead.toLong() },
                        "cache_write" to spent.sumOf { it.cacheCreation.toLong() },
                        "output" to spent.sumOf { it.output.toLong() },
                    )
                cost = said.cost
                turns += said.turns?.toInt() ?: 0
            }
        }
    }
}

private class Codex : Reading() {
    override fun read(at: Double, event: JsonObject) {
        val said = printed<CodexEvent>(event) ?: return
        val item = said.item
        if (said.type == "item.started" && item?.type == "command_execution") {
            open(item.id, at, item.command)
        } else if (said.type == "item.completed") {
            close(item?.id, at)
        } else if (said.type == "turn.completed") {
            val cached = said.usage?.cached?.toLong() ?: 0L
            val used =
                mapOf("cached_input" to cached, "input" to (said.usage?.input?.toLong() ?: 0L) - cached) +
                    ("output" to (said.usage?.output?.toLong() ?: 0L))
            turns += 1
            tokens = tokens.mapValues { (kind, count) -> count + (used[kind] ?: 0L) }
        }
    }
}

@Serializable
private class ClaudeEvent @SkippedByGeneratedSerializer constructor() {
    val type: String? = null
    val subtype: String? = null

    @SerialName("tool_use_id")
    val toolUse: String? = null
    val message: ClaudeMessage? = null
    val modelUsage: Map<String, ModelUsage> = emptyMap()

    @SerialName("total_cost_usd")
    val cost: Double? = null

    @SerialName("num_turns")
    val turns: Double? = null
}

@Serializable
private class ClaudeMessage @SkippedByGeneratedSerializer constructor() {
    val content: List<Block> = emptyList()
}

@Serializable
private class Block @SkippedByGeneratedSerializer constructor() {
    val type: String? = null
    val name: String? = null
    val id: String? = null

    @SerialName("tool_use_id")
    val toolUse: String? = null
    val input: JsonObject? = null
}

@Serializable
private class BashInput @SkippedByGeneratedSerializer constructor() {
    val command: String? = null

    @SerialName("run_in_background")
    val behind: Boolean = false
}

@Serializable
private class ModelUsage @SkippedByGeneratedSerializer constructor() {
    @SerialName("inputTokens")
    val input: Double = 0.0

    @SerialName("cacheReadInputTokens")
    val cacheRead: Double = 0.0

    @SerialName("cacheCreationInputTokens")
    val cacheCreation: Double = 0.0

    @SerialName("outputTokens")
    val output: Double = 0.0
}

@Serializable
private class CodexEvent @SkippedByGeneratedSerializer constructor() {
    val type: String? = null
    val item: CodexItem? = null
    val usage: CodexUsage? = null
}

@Serializable
private class CodexItem @SkippedByGeneratedSerializer constructor() {
    val id: String? = null
    val type: String? = null
    val command: String? = null
}

@Serializable
private class CodexUsage @SkippedByGeneratedSerializer constructor() {
    @SerialName("input_tokens")
    val input: Double? = null

    @SerialName("cached_input_tokens")
    val cached: Double? = null

    @SerialName("output_tokens")
    val output: Double? = null
}

private inline fun <reified T> printed(event: JsonObject): T? =
    try {
        PRINTED.decodeFromJsonElement<T>(event)
    } catch (_: IllegalArgumentException) {
        null
    }

private val PRINTED =
    Json {
        ignoreUnknownKeys = true
    }
private val TOKENS = listOf("input", "cached_input", "cache_write", "output")
private const val MILLION = 1e6
