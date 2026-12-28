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

import com.toasttab.entangler.client.child
import com.toasttab.entangler.client.has
import com.toasttab.entangler.client.items
import com.toasttab.entangler.client.number
import com.toasttab.entangler.client.text
import kotlinx.serialization.json.JsonObject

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

internal fun priced(model: String, tokens: Map<String, Long>, reported: Double?, rates: JsonObject): Double? {
    if (reported != null || !rates.has(model)) {
        return reported
    }
    return tokens.entries.fold(0.0) { sum, (kind, count) -> sum + count * (rates.child(model).number(kind) ?: 0.0) } / MILLION
}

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
        val blocks = event.child("message").items("content").filterIsInstance<JsonObject>()
        when (event.text("type")) {
            "assistant" ->
                blocks.filter { it.text("type") == "tool_use" && it.text("name") == "Bash" }.forEach { block ->
                    open(block.text("id"), at, block.child("input").text("command"), block.child("input").has("run_in_background"))
                }

            "user" ->
                blocks.filter { it.text("type") == "tool_result" }.forEach { close(it.text("tool_use_id"), at, started = true) }

            "system" ->
                if (event.text("subtype") == "task_notification") {
                    close(event.text("tool_use_id"), at)
                }

            "result" -> {
                val spent = event.child("modelUsage").values.filterIsInstance<JsonObject>()
                tokens = TOKENS.zip(MODEL_USAGE).associate { (kind, key) -> kind to spent.sumOf { it.number(key)?.toLong() ?: 0L } }
                cost = event.number("total_cost_usd")
                turns += event.number("num_turns")?.toInt() ?: 0
            }
        }
    }
}

private class Codex : Reading() {
    override fun read(at: Double, event: JsonObject) {
        val item = event.child("item")
        val kind = event.text("type")
        if (kind == "item.started" && item.text("type") == "command_execution") {
            open(item.text("id"), at, item.text("command"))
        } else if (kind == "item.completed") {
            close(item.text("id"), at)
        } else if (kind == "turn.completed") {
            val spent = event.child("usage")
            val cached = spent.number("cached_input_tokens")?.toLong() ?: 0L
            val used = mapOf("cached_input" to cached, "input" to (spent.number("input_tokens")?.toLong() ?: 0L) - cached) +
                ("output" to (spent.number("output_tokens")?.toLong() ?: 0L))
            turns += 1
            tokens = tokens.mapValues { (kind, count) -> count + (used[kind] ?: 0L) }
        }
    }
}

private val TOKENS = listOf("input", "cached_input", "cache_write", "output")
private val MODEL_USAGE = listOf("inputTokens", "cacheReadInputTokens", "cacheCreationInputTokens", "outputTokens")
private const val MILLION = 1e6
