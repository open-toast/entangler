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

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.io.path.exists
import kotlin.io.path.useLines

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class InHooks(
    @EncodeDefault val hooks: Int = 0,
    @EncodeDefault @SerialName("hook_seconds") val hookSeconds: Double = 0.0,
    @EncodeDefault val analyses: Int = 0,
    @EncodeDefault @SerialName("analyses_cached") val analysesCached: Int = 0,
    @EncodeDefault @SerialName("analysis_seconds") val analysisSeconds: Double = 0.0,
    @EncodeDefault @SerialName("findings_told") val findingsTold: Int = 0,
    @EncodeDefault @SerialName("stops_held") val stopsHeld: Int = 0,
)

@Serializable
internal data class ShapeNote(
    val missing: List<String>,
    val present: List<String>,
    val kept: List<String>,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class Check(
    @EncodeDefault val passes: Boolean = false,
    @EncodeDefault val seconds: Double = 0.0,
    @EncodeDefault val failed: List<String> = emptyList(),
    @EncodeDefault val note: String = "",
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class Grade(
    @EncodeDefault @SerialName("shape_passes") val shapePasses: Boolean = false,
    @SerialName("shape_note") val shapeNote: ShapeNote? = null,
    @SerialName("tests_before") val testsBefore: Int? = null,
    @SerialName("tests_after") val testsAfter: Int? = null,
    @SerialName("files_changed") val filesChanged: Int? = null,
    @EncodeDefault val checks: Map<String, Check> = emptyMap(),
    @EncodeDefault val passes: Boolean = false,
    val run: String? = null,
) {
    fun failing(): List<String> =
        checks.filterValues { !it.passes }.keys.toList() + if (shapePasses) emptyList() else listOf("shape")
}

@Serializable
internal data class Unapplied(
    val passes: Boolean,
    @SerialName("apply_error") val error: String,
    val checks: Map<String, Check>,
    @SerialName("shape_passes") val shapePasses: Boolean,
    val run: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class ResultRow(
    @EncodeDefault val run: String = "",
    val stream: String? = null,
    @EncodeDefault val task: String = "",
    @EncodeDefault val level: String = "",
    @Suppress("NoRawJson")
    @EncodeDefault val kind: JsonElement = JsonNull,
    @EncodeDefault val harness: String = "",
    @EncodeDefault val model: String = "",
    @EncodeDefault val arm: String = "",
    @EncodeDefault val seconds: Double = 0.0,
    @EncodeDefault @SerialName("cost_usd") val cost: Double? = null,
    @EncodeDefault val tokens: Map<String, Long> = emptyMap(),
    @EncodeDefault val turns: Int = 0,
    @EncodeDefault @SerialName("shell_commands") val shells: Int = 0,
    @EncodeDefault @SerialName("gradle_runs") val gradleRuns: Int = 0,
    @EncodeDefault @SerialName("gradle_seconds") val gradleSeconds: Double = 0.0,
    @EncodeDefault @SerialName("gradle_commands") val gradleCommands: List<String> = emptyList(),
    @EncodeDefault val exit: Int = 0,
    @EncodeDefault val errors: String = "",
    @EncodeDefault val ran: Boolean = true,
    val deferred: Boolean? = null,
    @SerialName("shape_passes") val shapePasses: Boolean? = null,
    @SerialName("shape_note") val shapeNote: ShapeNote? = null,
    @SerialName("tests_before") val testsBefore: Int? = null,
    @SerialName("tests_after") val testsAfter: Int? = null,
    @SerialName("files_changed") val filesChanged: Int? = null,
    val checks: Map<String, Check>? = null,
    val passes: Boolean? = null,
    @EncodeDefault val entangler: InHooks? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class QualityGrade(
    @EncodeDefault val run: String = "",
    @EncodeDefault val pass: Int = 0,
    @EncodeDefault val judge: String = "",
    @EncodeDefault val access: String = "",
    @EncodeDefault @SerialName("diff_bytes") val diffBytes: Int = 0,
    @EncodeDefault val truncated: Boolean = false,
    @EncodeDefault @SerialName("cost_usd") val cost: Double? = null,
    @EncodeDefault val correctness: Int = 0,
    @EncodeDefault val completeness: Int = 0,
    @EncodeDefault val idiom: Int = 0,
    @EncodeDefault val scope: Int = 0,
    @EncodeDefault val tests: Int = 0,
    @EncodeDefault val overall: Int = 0,
    @EncodeDefault val suppressions: Int = 0,
    @EncodeDefault val defect: String = "",
    @EncodeDefault val reason: String = "",
) {
    val dimensions: List<Int>
        get() = listOf(correctness, completeness, idiom, scope, tests)
}

internal inline fun <reified T> rows(file: Path): List<T> =
    if (file.exists()) file.useLines { lines -> lines.mapNotNull { line -> row<T>(line) }.toList() } else emptyList()

internal inline fun <reified T> row(line: String): T? =
    try {
        ROWS.decodeFromString<T>(line)
    } catch (_: IllegalArgumentException) {
        null
    }

internal inline fun <reified T> line(row: T): String =
    ROWS.encodeToString(row)

internal inline fun <reified T> record(file: Path, row: T) {
    Files.writeString(file, line(row) + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
}

internal fun note(file: Path, text: Any) {
    Files.writeString(file, "$text\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
}

internal fun <T : Any> T?.needed(name: String): T =
    this ?: error("no \"$name\"")

@PublishedApi
internal val ROWS =
    Json {
        ignoreUnknownKeys = true
    }
