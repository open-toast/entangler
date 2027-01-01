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

package com.toasttab.entangler.workspace

import com.toasttab.entangler.analyzer.api.Apart
import com.toasttab.entangler.analyzer.api.CompileWiring
import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.ResourceTask
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.TreeReport
import com.toasttab.entangler.analyzer.api.VariantsApart
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.strings
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Use each reader from one thread at a time. Reading a model updates unsynchronized caches shared across models.
 */
internal class WiringReader(
    parsers: List<SectionParser>
) : Sharing {
    private val parsers = parsers.associateBy { it.id }
    private val strings = HashMap<String, String>()
    private val patterns = HashMap<Pair<List<String>, List<String>>, Patterns>()
    private val sets = HashMap<List<String>, Set<String>>()
    private val classpaths = HashMap<List<String>, List<String>>()
    private val same = HashMap<Any, Any>()

    fun build(build: String, stored: StoredModel): BuildModel =
        BuildModel(
            stored.follows.mapNotNull { follow -> follow.tool?.let { Follow(it, follow.version, follow.catalog, follow.key) } },
            shared(stored.shared),
            stored.projects.map { project(build, ProjectReport.of(it)) }
        )

    fun shared(stored: Map<String, Map<String, JsonObject>>): Map<String, Map<String, Any>> =
        stored
            .mapNotNull { (section, held) ->
                val parser = parsers[section] ?: return@mapNotNull null
                section to held.mapNotNull { (id, entry) -> read { parser.shared(entry) }?.let { id to it } }.toMap()
            }
            .toMap()

    fun project(build: String, report: ProjectReport): ProjectWiring =
        ProjectWiring(
            build = build,
            path = report.path,
            dir = text(report.dir),
            script = report.script,
            scriptHash = report.scriptHash ?: NO_SCRIPT,
            sets = report.sets?.let(::texts),
            synced = Instant.ofEpochMilli(report.synced),
            included = report.included,
            compile =
            report.compile?.let { compile ->
                val resources = compile.resources.mapValues { (_, task) -> ResourceTask(task.task, task.variant, task.transitive) }
                CompileWiring(compile.models, compile.libraries, compile.apart?.let(::apart), compile.writers, resources)
            },
            sections = sections(report.sections),
            offers = report.offers,
            classes = report.classes,
            tasks = report.tasks.entries.associate { (task, analyzers) -> text(task) to sharedSet(analyzers) },
            umbrellas = sharedSet(report.umbrellas),
            compiles = report.compiles,
            generates = report.generates,
            builders = report.builders,
            friends = report.friends,
            fixtures = report.fixtures,
            sources = report.sources,
            classpaths = report.classpaths.mapValues { (_, paths) -> jars(paths) },
            outputs = report.outputs,
            unread = report.unread,
            awaited = report.awaited,
            unvisited = report.unvisited,
            began = Instant.ofEpochMilli(report.began.takeIf { it > 0 } ?: report.synced),
        )

    private fun sections(reported: Map<String, JsonObject>): Map<String, Any> =
        reported
            .mapNotNull { (id, section) ->
                val parser = parsers[id] ?: return@mapNotNull null
                read { parser.project(section, this) }?.let { id to it }
            }
            .toMap()

    private fun <T : Any> read(parse: () -> T): T? =
        try {
            parse()
        } catch (_: SerializationException) {
            null
        }

    @Suppress("NoRawJson")
    private fun apart(source: JsonObject): VariantsApart? {
        val from = source.str("from") ?: return null
        val kinds =
            (source.keys - "from").associateWith { kind ->
                source
                    .obj(kind)
                    ?.let { variants ->
                        variants.keys
                            .mapNotNull { variant ->
                                variants.obj(variant)?.let { variant to Apart(it.strings("lacks"), it.strings("has")) }
                            }
                            .toMap()
                    }
                    .orEmpty()
            }
        return VariantsApart(from, kinds)
    }

    override fun trees(reported: List<TreeReport>): List<Tree> =
        reported.map { Tree(text(it.path), patterns(it.includes, it.excludes), it.listed) }

    override fun patterns(includes: List<String>, excludes: List<String>): Patterns =
        patterns.getOrPut(includes to excludes) { Patterns(includes, excludes) }

    override fun text(text: String): String =
        strings.getOrPut(text) { text }

    override fun texts(texts: List<String>): List<String> =
        texts.map(::text)

    override fun jars(paths: List<String>): List<String> =
        classpaths.getOrPut(paths) { texts(paths) }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> same(value: T, finish: (T) -> T): T =
        same.getOrPut(value) { finish(value) } as T

    private fun sharedSet(names: List<String>): Set<String> =
        sets.getOrPut(names.sorted()) { names.mapTo(mutableSetOf(), ::text) }
}

internal const val SHARED = "shared"

internal const val SECTIONS = "sections"

@Serializable
internal class StoredStanding(
    val own: String,
    val at: String,
    val reasons: Map<String, String>,
    val model: String = "",
) {
    companion object {
        fun storedAs(file: Path): String? =
            runCatching {
                val facts = Files.readAttributes(file, "unix:dev,ino,size,lastModifiedTime,ctime")
                val times = listOf("lastModifiedTime", "ctime").map { (facts.getValue(it) as FileTime).to(TimeUnit.NANOSECONDS) }
                (listOf(facts["dev"], facts["ino"], facts["size"]) + times).joinToString(":")
            }
                .getOrNull()

        fun read(file: Path): Map<String, StoredStanding> =
            runCatching { STORED.decodeFromString<Map<String, StoredStanding>>(file.readText()) }.getOrDefault(emptyMap())

        fun write(file: Path, all: Map<String, StoredStanding>) {
            val written = file.resolveSibling("${file.name}.part")
            written.writeText(STORED.encodeToString(all))
            Files.move(written, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

@Suppress("NoRawJson")
@Serializable
internal class StoredModel(
    val format: Int = 0,
    val follows: List<StoredFollow> = emptyList(),
    val shared: Map<String, Map<String, JsonObject>> = emptyMap(),
    val projects: List<JsonObject> = emptyList(),
) {
    fun text(): String {
        val plain = STORED.encodeToJsonElement(this).jsonObject
        val counts = LinkedHashMap<String, Int>()
        plain.eachString { counts.merge(it, 1, Int::plus) }
        val repeated = counts.filter { (text, count) -> count > 1 && text.length > REFERENCE_LENGTH }.keys.toList()
        val places = repeated.withIndex().associate { (place, text) -> text to JsonPrimitive("$REFERENCE$place") }
        val written = plain.replaced { text -> places[text] ?: JsonPrimitive(if (text.startsWith(REFERENCE)) REFERENCE + text else text) }
        return STORED.encodeToString(JsonObject(mapOf(STRINGS to JsonArray(repeated.map(::JsonPrimitive))) + written.jsonObject))
    }

    companion object {
        fun read(text: String): StoredModel? =
            try {
                val written = STORED.decodeFromString<JsonObject>(text)
                val repeated = (written[STRINGS] as? JsonArray).orEmpty().map { JsonPrimitive(it.jsonPrimitive.content) }
                val plain =
                    JsonObject(written - STRINGS).replaced { string ->
                        when {
                            string.startsWith(REFERENCE + REFERENCE) -> JsonPrimitive(string.drop(REFERENCE.length))
                            string.startsWith(REFERENCE) -> repeated[string.drop(REFERENCE.length).toInt()]
                            else -> null
                        }
                    }
                STORED.decodeFromJsonElement<StoredModel>(plain)
            } catch (_: SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: IndexOutOfBoundsException) {
                null
            }
    }
}

@Serializable
internal class StoredFollow(
    val tool: String? = null,
    val version: String = "",
    val catalog: String = "",
    val key: String = "",
)

@Serializable
internal class ProjectReport @SkippedByGeneratedSerializer constructor() {
    val path: String = ""
    val dir: String = ""
    val script: String? = null
    val scriptHash: String? = null

    val read: String? = null

    val sets: List<String>? = null

    val synced: Long = 0

    val began: Long = 0
    val included: List<String> = emptyList()
    val compile: CompileReport? = null
    val sections: Map<String, JsonObject> = emptyMap()
    val offers: List<List<String>> = emptyList()
    val classes: List<String> = emptyList()
    val tasks: Map<String, List<String>> = emptyMap()
    val umbrellas: List<String> = emptyList()
    val compiles: List<String> = emptyList()
    val generates: List<String> = emptyList()
    val builders: Map<String, String> = emptyMap()

    val friends: Map<String, List<String>>? = null
    val fixtures: List<List<String>> = emptyList()

    val sources: Map<String, List<String>>? = null
    val classpaths: Map<String, List<String>> = emptyMap()
    val outputs: Map<String, String> = emptyMap()
    val unread: Map<String, String> = emptyMap()
    val awaited: Map<String, String> = emptyMap()
    val unvisited: String? = null

    companion object {
        fun of(project: JsonObject): ProjectReport =
            STORED.decodeFromJsonElement<ProjectReport>(project)
    }
}

@Serializable
internal class CompileReport @SkippedByGeneratedSerializer constructor() {
    val models: List<String> = emptyList()
    val libraries: Map<String, List<String>> = emptyMap()
    val writers: List<String> = emptyList()

    val apart: JsonObject? = null
    val resources: Map<String, ResourceReport> = emptyMap()
}

@Serializable
internal class ResourceReport @SkippedByGeneratedSerializer constructor() {
    val task: String = ""
    val variant: String = ""
    val transitive: Boolean = false
}

@Suppress("NoRawJson")
private fun JsonElement.eachString(each: (String) -> Unit) {
    when (this) {
        is JsonObject -> values.forEach { it.eachString(each) }

        is JsonArray -> forEach { it.eachString(each) }

        is JsonPrimitive -> {
            if (isString) {
                each(content)
            }
        }
    }
}

@Suppress("NoRawJson")
private fun JsonElement.replaced(other: (String) -> JsonPrimitive?): JsonElement =
    when (this) {
        is JsonObject -> JsonObject(mapValues { (_, value) -> value.replaced(other) })
        is JsonArray -> JsonArray(map { it.replaced(other) })
        is JsonPrimitive -> if (isString) other(content) ?: this else this
    }

private const val STRINGS = "strings"

private const val REFERENCE = "~"

private const val REFERENCE_LENGTH = 6

private val STORED =
    Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        encodeDefaults = true
    }
