package com.toasttab.entangler.session

import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.harness.Event
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.toMicros
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
            tasks?.let { put("tasks", it) }
            put("analyses", buildJsonArray { analyses.forEach(::add) })
            put(
                "told",
                buildJsonArray {
                    fresh.forEach { told ->
                        addJsonObject {
                            put("file", told.relPath)
                            put("analyzer", told.finding.analyzer)
                            put("rule", told.finding.rule)
                            put("line", told.finding.line)
                        }
                    }
                },
            )
        }
}

private const val NOTE_KEPT = 300
