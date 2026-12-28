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
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.VariantsApart
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.lists
import com.toasttab.entangler.analyzer.api.long
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.strings
import kotlinx.serialization.json.JsonObject
import java.time.Instant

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

    fun build(build: String, source: JsonObject): BuildModel {
        val follows =
            source.list("follows").filterIsInstance<JsonObject>().mapNotNull { follow ->
                Follow(
                    follow.str("tool") ?: return@mapNotNull null,
                    follow.str("version").orEmpty(),
                    follow.str("catalog").orEmpty(),
                    follow.str("key").orEmpty()
                )
            }
        return BuildModel(follows, shared(source.obj(SHARED)), source.list("projects").filterIsInstance<JsonObject>().map { project(build, it) })
    }

    fun shared(stored: JsonObject?): Map<String, Map<String, Any>> =
        stored?.keys.orEmpty().mapNotNull { section ->
            val parser = parsers[section] ?: return@mapNotNull null
            val held = stored?.obj(section)
            section to held?.keys.orEmpty().mapNotNull { id -> held?.obj(id)?.let { id to parser.shared(it) } }.toMap()
        }.toMap()

    fun project(build: String, source: JsonObject): ProjectWiring =
        ProjectWiring(
            build = build,
            path = source.str("path").orEmpty(),
            dir = text(source.str("dir").orEmpty()),
            script = source.str("script"),
            scriptHash = source.str("scriptHash") ?: NO_SCRIPT,
            sets = if ("sets" in source) texts(source.strings("sets")) else null,
            synced = Instant.ofEpochMilli(source.long("synced") ?: 0),
            included = source.strings("included"),
            compile = source.obj("compile")?.let(::compile),
            sections = sections(source.obj(SECTIONS)),
            offers = source.lists("offers"),
            classes = source.strings("classes"),
            tasks = source.obj("tasks")?.let { tasks -> tasks.keys.associate { text(it) to sharedSet(tasks.strings(it)) } }.orEmpty(),
            umbrellas = sharedSet(source.strings("umbrellas")),
        )

    private fun sections(reported: JsonObject?): Map<String, Any> =
        reported?.keys.orEmpty().mapNotNull { id ->
            val parser = parsers[id] ?: return@mapNotNull null
            reported?.obj(id)?.let { id to parser.project(it, this) }
        }.toMap()

    private fun compile(source: JsonObject): CompileWiring =
        CompileWiring(
            models = source.strings("models"),
            libraries = source.obj("libraries")?.let { reported -> reported.keys.associateWith(reported::strings) }.orEmpty(),
            apart = source.obj("apart")?.let(::apart)
        )

    private fun apart(source: JsonObject): VariantsApart? {
        val from = source.str("from") ?: return null
        val kinds =
            (source.keys - "from").associateWith { kind ->
                source.obj(kind)?.let { variants ->
                    variants.keys.mapNotNull { variant ->
                        variants.obj(variant)?.let { variant to Apart(it.strings("lacks"), it.strings("has")) }
                    }.toMap()
                }.orEmpty()
            }
        return VariantsApart(from, kinds)
    }

    override fun trees(source: JsonObject, key: String): List<Tree> =
        source.list(key).filterIsInstance<JsonObject>().map { Tree(text(it.str("path").orEmpty()), patterns(it)) }

    override fun patterns(source: JsonObject): Patterns =
        patterns.getOrPut(source.strings("includes") to source.strings("excludes")) {
            Patterns(source.strings("includes"), source.strings("excludes"))
        }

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
