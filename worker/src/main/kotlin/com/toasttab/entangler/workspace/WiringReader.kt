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
import com.toasttab.entangler.analyzer.api.BufModule
import com.toasttab.entangler.analyzer.api.BufWiring
import com.toasttab.entangler.analyzer.api.CompilerSettings
import com.toasttab.entangler.analyzer.api.DetektTask
import com.toasttab.entangler.analyzer.api.DetektWiring
import com.toasttab.entangler.analyzer.api.LintWiring
import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SpotlessFormat
import com.toasttab.entangler.analyzer.api.SpotlessStep
import com.toasttab.entangler.analyzer.api.SpotlessWiring
import com.toasttab.entangler.analyzer.api.StepState
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.VariantsApart
import com.toasttab.entangler.bool
import com.toasttab.entangler.list
import com.toasttab.entangler.lists
import com.toasttab.entangler.long
import com.toasttab.entangler.obj
import com.toasttab.entangler.str
import com.toasttab.entangler.strings
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.util.Base64

internal class WiringReader {
    private val strings = HashMap<String, String>()
    private val patterns = HashMap<Pair<List<String>, List<String>>, Patterns>()
    private val sets = HashMap<List<String>, Set<String>>()
    private val classpaths = HashMap<List<String>, List<String>>()
    private val compilers = HashMap<CompilerSettings, CompilerSettings>()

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
        val states =
            source.obj("states")?.entries?.mapNotNull { (id, state) ->
                (state as? JsonObject)?.let {
                    id to
                        StepState(Base64.getDecoder().decode(it.str("bytes").orEmpty()), it.strings("local"), it.strings("fetched"))
                }
            }.orEmpty().toMap()
        return BuildModel(
            follows,
            states,
            source.list("projects").filterIsInstance<JsonObject>().map {
                project(build, it)
            }
        )
    }

    fun project(build: String, source: JsonObject): ProjectWiring =
        ProjectWiring(
            build = build,
            path = source.str("path").orEmpty(),
            dir = shared(source.str("dir").orEmpty()),
            script = source.str("script"),
            scriptHash = source.str("scriptHash") ?: NO_SCRIPT,
            sets = if ("sets" in source) shared(source.strings("sets")) else null,
            synced = Instant.ofEpochMilli(source.long("synced") ?: 0),
            included = source.strings("included"),
            detekt = source.obj("detekt")?.let(::detekt),
            lint = source.obj("lint")?.let(::lint),
            spotless = source.obj("spotless")?.let(::spotless),
            buf = source.obj("buf")?.let(::buf),
            offers = source.lists("offers"),
            classes = source.strings("classes"),
            tasks = source.obj("tasks")?.let { tasks -> tasks.keys.associate { shared(it) to sharedSet(tasks.strings(it)) } }.orEmpty(),
            umbrellas = sharedSet(source.strings("umbrellas")),
        )

    private fun detekt(source: JsonObject): DetektWiring =
        DetektWiring(
            version = source.str("version"),
            plugins = shared(source.strings("plugins")),
            classpath = jars(source.strings("classpath")),
            pluginClasspath = jars(source.strings("pluginClasspath")),
            unable = source.str("unable"),
            tasks =
            source.list("tasks").filterIsInstance<JsonObject>().map { task ->
                DetektTask(
                    name = shared(task.str("name").orEmpty()),
                    typed = task.bool("typed"),
                    checked = task.bool("checked"),
                    configs = shared(task.strings("configs")),
                    baseline = task.str("baseline")?.let(::shared),
                    buildUponDefaultConfig = task.bool("buildUponDefaultConfig"),
                    jvmTarget = task.str("jvmTarget")?.let(::shared),
                    compiler = task.obj("compiler")?.let(::compiler),
                    sources = trees(task, "sources"),
                    patterns = patterns(task),
                )
            },
        )

    private fun compiler(source: JsonObject): CompilerSettings {
        val optIn = source.strings("optIn").takeIf { it.isNotEmpty() }?.let { listOf("-opt-in", it.joinToString(",")) }.orEmpty()
        val explicitApi = listOfNotNull(source.str("explicitApi")?.let { "-Xexplicit-api=$it" })
        val settings =
            CompilerSettings(
                languageVersion = source.str("languageVersion"),
                apiVersion = source.str("apiVersion"),
                arguments = source.strings("arguments") + optIn + explicitApi,
                plugins = source.strings("plugins"),
                pluginOptions = source.strings("pluginOptions"),
                unable = source.str("unable"),
            )
        return compilers.getOrPut(settings) { settings.copy(plugins = jars(settings.plugins)) }
    }

    private fun lint(source: JsonObject): LintWiring =
        LintWiring(
            agp = source.str("agp")?.let(::shared),
            version = source.str("version")?.let(::shared),
            checks = shared(source.strings("checks")),
            config = source.str("config")?.let(::shared),
            baseline = source.str("baseline")?.let(::shared),
            models = source.strings("models"),
            libraries = source.obj("libraries")?.let { reported -> reported.keys.associateWith(reported::strings) }.orEmpty(),
            apart = source.obj("apart")?.let(::apart),
            variants = source.obj("variants")?.let { reported -> reported.keys.associateWith { shared(reported.strings(it)) } }.orEmpty(),
            groovy = shared(source.strings("groovy")),
            classpath = jars(source.strings("classpath")),
            unable = source.str("unable"),
            dependencies = source.bool("dependencies"),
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

    private fun spotless(source: JsonObject): SpotlessWiring =
        SpotlessWiring(
            lib = shared(source.strings("lib")),
            formats =
            source.list("formats").filterIsInstance<JsonObject>().map { format ->
                SpotlessFormat(
                    name = shared(format.str("name").orEmpty()),
                    ending = shared(format.str("ending").orEmpty()),
                    encoding = shared(format.str("encoding").orEmpty()),
                    targets = trees(format, "targets"),
                    excluded = trees(format, "excluded"),
                    steps = format.list("steps").filterIsInstance<JsonObject>().map {
                        SpotlessStep(shared(it.str("name").orEmpty()), shared(it.str("state").orEmpty()))
                    },
                    unable = format.str("unable"),
                )
            },
        )

    private fun buf(source: JsonObject): BufWiring =
        BufWiring(
            dir = shared(source.str("dir").orEmpty()),
            exe = source.str("exe"),
            config = source.str("config"),
            configHash = source.str("configHash"),
            formats = source.bool("format"),
            workspaceFile = source.bool("workspaceFile"),
            modules = source.list("modules").filterIsInstance<JsonObject>().map {
                BufModule(shared(it.str("dir").orEmpty()), shared(it.str("name").orEmpty()), it.bool("linted"))
            },
            workspace = source.str("workspace"),
            unable = source.str("unable"),
        )

    private fun trees(source: JsonObject, key: String): List<Tree> =
        source.list(key).filterIsInstance<JsonObject>().map { Tree(shared(it.str("path").orEmpty()), patterns(it)) }

    private fun patterns(source: JsonObject): Patterns =
        patterns.getOrPut(source.strings("includes") to source.strings("excludes")) {
            Patterns(source.strings("includes"), source.strings("excludes"))
        }

    private fun shared(text: String): String =
        strings.getOrPut(text) { text }

    private fun shared(texts: List<String>): List<String> =
        texts.map(::shared)

    private fun jars(paths: List<String>): List<String> =
        classpaths.getOrPut(paths) { shared(paths) }

    private fun sharedSet(names: List<String>): Set<String> =
        sets.getOrPut(names.sorted()) { names.mapTo(mutableSetOf(), ::shared) }
}
