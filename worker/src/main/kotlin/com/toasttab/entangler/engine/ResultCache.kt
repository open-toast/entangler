package com.toasttab.entangler.engine

import com.toasttab.entangler.int
import com.toasttab.entangler.list
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class ResultCache(private val directory: Path, private val memoryLimit: Int) {
    private val memory =
        object : LinkedHashMap<String, Analysis>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Analysis>): Boolean =
                size > memoryLimit
        }

    fun get(key: String): Analysis? {
        synchronized(memory) { memory[key] }?.let { return it }
        val file = file(key)
        if (!file.exists()) {
            return null
        }
        val stored = runCatching { parseObject(file.readText())?.let(::decode) }.getOrNull() ?: return null
        synchronized(memory) { memory[key] = stored }
        return stored
    }

    fun put(key: String, analysis: Analysis) {
        if (analysis.outcome == Outcome.FAILED) {
            return
        }
        val stored = analysis.asCached()
        synchronized(memory) { memory[key] = stored }
        val file = file(key)
        file.parent.createDirectories()
        val pending = file.resolveSibling("${file.fileName}.${Thread.currentThread().threadId()}")
        pending.writeText(encode(stored).toString())
        Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun file(key: String): Path =
        directory.resolve("results/${key.take(2)}/$key.json")

    private fun encode(analysis: Analysis): JsonObject =
        buildJsonObject {
            put("outcome", analysis.outcome.name)
            put("note", analysis.note)
            put("millis", analysis.millis)
            putJsonArray("findings") {
                for (finding in analysis.findings) {
                    addJsonObject {
                        put("analyzer", finding.analyzer)
                        put("rule", finding.rule)
                        put("message", finding.message)
                        put("line", finding.line)
                        put("column", finding.column)
                    }
                }
            }
        }

    private fun decode(stored: JsonObject): Analysis =
        Analysis(
            outcome = Outcome.valueOf(stored.str("outcome") ?: "FAILED"),
            findings =
                stored.list("findings").filterIsInstance<JsonObject>().map {
                    Finding(it.str("analyzer").orEmpty(), it.str("rule").orEmpty(), it.str("message").orEmpty(), it.int("line") ?: 0, it.int("column") ?: 0)
                },
            note = stored.str("note"),
            millis = (stored.int("millis") ?: 0).toLong(),
            cached = true,
        )
}
