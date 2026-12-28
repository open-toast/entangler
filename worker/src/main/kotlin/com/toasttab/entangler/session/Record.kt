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

package com.toasttab.entangler.session

import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.toMicros
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Duration
import java.time.Instant

internal class Record {
    private val analyses = mutableListOf<JsonObject>()
    val late = sortedSetOf<String>()
    var pending = 0
    var withheld = 0
    var later = 0
    var unresolved = -1
    var resolved = -1
    var unanalyzed = 0
    val released = mutableListOf<String>()
    var tasks: JsonObject? = null

    val analyzed: Boolean
        get() = analyses.isNotEmpty() || pending > 0

    fun note(relPath: String, analyzer: String, analysis: Analysis) {
        analyses +=
            buildJsonObject {
                put("file", relPath)
                put("analyzer", analyzer)
                put("outcome", analysis.verdict.outcome.name)
                put("micros", analysis.took.toMicros())
                put("cached", analysis.cached)
                put("findings", analysis.verdict.findings.size)
                put("note", analysis.verdict.note?.lineSequence()?.firstOrNull()?.take(NOTE_KEPT))
            }
    }

    fun entry(event: Event, started: Duration, fresh: List<Told>, blocked: Boolean): JsonObject =
        buildJsonObject {
            put("at", Instant.now().toEpochMilli())
            put("session", event.session)
            put("harness", event.harness.name)
            put("event", event.moment.label)
            event.agent?.let { put("agent", it) }
            put("tool", event.tool)
            put("micros", (monotonic() - started).toMicros())
            put("pending", pending)
            put("withheld", withheld)
            put("later", later)
            put("blocked", blocked)
            if (unresolved >= 0) {
                put("unresolved", unresolved)
                put("resolved", resolved)
                put("unanalyzed", unanalyzed)
            }
            if (event.listed.isNotEmpty()) {
                putJsonArray("listed") { event.listed.forEach { add(it) } }
            }
            if (released.isNotEmpty()) {
                putJsonArray("released") { released.forEach { add(it) } }
            }
            tasks?.let { put("tasks", it) }
            putJsonArray("analyses") { analyses.forEach(::add) }
            putJsonArray("told") {
                fresh.forEach { told ->
                    addJsonObject {
                        put("file", told.relPath)
                        put("analyzer", told.finding.analyzer)
                        put("rule", told.finding.rule)
                        put("line", told.finding.line)
                    }
                }
            }
        }
}

private const val NOTE_KEPT = 300
