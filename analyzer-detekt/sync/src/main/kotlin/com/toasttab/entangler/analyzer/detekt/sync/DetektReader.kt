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

package com.toasttab.entangler.analyzer.detekt.sync

import com.toasttab.entangler.sync.Entry
import com.toasttab.entangler.sync.ProjectReader
import com.toasttab.entangler.sync.Section
import com.toasttab.entangler.sync.SectionReader
import com.toasttab.entangler.sync.TaskGraph
import com.toasttab.entangler.sync.call
import com.toasttab.entangler.sync.entry
import com.toasttab.entangler.sync.field
import com.toasttab.entangler.sync.implements
import com.toasttab.entangler.sync.read
import com.toasttab.entangler.sync.readOrNull
import com.toasttab.entangler.sync.trees
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.util.PatternFilterable

private const val DETEKT_TASK = "dev.detekt.gradle.Detekt"
private const val SCRIPTING = "org.jetbrains.kotlin:kotlin-scripting-compiler-embeddable:"

private typealias PluginJars = MutableMap<List<List<String>>, Result<List<String>>>

/** A reader for the project's detekt version, plugins, jars and tasks. */
class DetektReader : SectionReader {
    override val id: String = "detekt"
    override val owns: List<String> = listOf("dev.detekt.")

    override fun read(reader: ProjectReader): Section? {
        val tasks = reader.detektTasks(hashMapOf())
        tasks.forEach { reader.analysis[checkNotNull(it["name"]) as String] = if (it["typed"] == true) "detekt-tr" else "detekt" }
        if (tasks.isEmpty()) {
            return null
        }
        val detekt = reader.detekt(tasks)
        return object : Section {
            override fun entry(graph: TaskGraph): Entry {
                tasks.forEach { it["checked"] = it["name"] in graph.checked }
                return detekt
            }
        }
    }
}

private fun ProjectReader.detektTasks(jars: PluginJars): List<Entry> =
    types
        .filterValues { it == DETEKT_TASK }
        .keys
        .map { name ->
            val detekt = task(name)
            val libraries = detekt.read<ConfigurableFileCollection>("libraries")
            val typed = libraries.from.isNotEmpty()
            val sources = trees(detekt.field("sourceFiles"))
            val linked = if (typed) linked(libraries, sources.mapNotNull { it["path"] as? String }) else Linked(null, null)
            val compile = linked.compile?.let(::task)
            entry(
                "name" to name,
                "typed" to typed,
                "configs" to detekt.read<FileCollection>("config").files.map(::rel),
                "baseline" to detekt.read<Provider<FileSystemLocation>>("baseline").orNull?.asFile?.let(::rel),
                "buildUponDefaultConfig" to detekt.read<Provider<Boolean>>("buildUponDefaultConfig").getOrElse(false),
                "jvmTarget" to detekt.read<Provider<String>>("jvmTarget").orNull,
                "compiler" to if (typed) compiler(detekt, compile, linked.unknown, jars) else null,
                "compile" to linked.compile,
                "unknown" to linked.unknown,
                "via" to linked.via,
                "sources" to sources,
                "includes" to (detekt as PatternFilterable).includes.toList(),
                "excludes" to detekt.excludes.toList()
            )
        }
        .filter { (checkNotNull(it["sources"]) as List<*>).isNotEmpty() }

private fun ProjectReader.compiler(detekt: Task, compile: Task?, unknown: String?, jars: PluginJars): Entry {
    val compiler =
        entry(
            "languageVersion" to detekt.readOrNull<Provider<String>>("languageVersion")?.orNull,
            "apiVersion" to detekt.readOrNull<Provider<String>>("apiVersion")?.orNull,
            "arguments" to detekt.readOrNull<Provider<List<String>>>("freeCompilerArgs")?.orNull.orEmpty(),
            "optIn" to detekt.readOrNull<Provider<List<String>>>("optIn")?.orNull.orEmpty(),
            "explicitApi" to detekt.readOrNull<Provider<String>>("explicitApi")?.orNull
        )
    if (compile == null) {
        compiler["unable"] = unknown
        return compiler
    }
    try {
        compiler["plugins"] = pluginJars(compile.read("pluginClasspath"), jars)
        compiler["pluginOptions"] =
            compile.read<Provider<List<Any>>>("pluginOptions").get().flatMap { config ->
                @Suppress("UNCHECKED_CAST")
                val options = checkNotNull(call(config.javaClass.getMethod("allOptions"), config)) as Map<String, List<Any>>
                options.flatMap { (plugin, set) ->
                    set.map { "plugin:$plugin:${it.read<String>("key")}=${it.read<String>("value").replace("$checkout/", CHECKOUT)}" }
                }
            }
    } catch (failure: Exception) {
        compiler["unable"] = unable(failure)
    }
    return compiler
}

private fun ProjectReader.pluginJars(classpath: ConfigurableFileCollection, jars: PluginJars): List<String> {
    val declared =
        classpath.from.map { held ->
            (held as? Configuration)
                ?.allDependencies
                ?.takeIf { all -> all.none { it is FileCollectionDependency } }
                ?.map { "${it.group}:${it.name}:${it.version}" }
        }
    if (declared.any { it == null }) {
        return classpath.files.map(::rel)
    }
    val known = declared.filterNotNull()
    if (known.flatten().all { it.startsWith(SCRIPTING) }) {
        return emptyList()
    }
    return jars.getOrPut(known) { runCatching { classpath.files.map(::rel) } }.getOrThrow()
}

private class Linked(
    val compile: String?,
    val unknown: String?,
    val via: String? = null,
)

/**
 * Use [ProjectReader.producer] to inspect the provider in [libraries] directly. Gradle won't expose its files until the
 * tasks that write them have run.
 */
private fun ProjectReader.linked(libraries: ConfigurableFileCollection, sources: List<String>): Linked {
    val made = libraries.from.map { held -> runCatching { producer(held)?.takeIf { implements(classes[it], KOTLIN_COMPILE) } } }
    val wired = made.mapNotNull { it.getOrNull() }.distinct().sorted()
    if (wired.isNotEmpty()) {
        return if (wired.size == 1) Linked(wired.single(), null, PROVIDER) else Linked(null, "${wired.joinToString(" and ")} $SEVERAL")
    }
    val unavailable = made.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { "$UNAVAILABLE: ${why(it)}, and " }.orEmpty()
    val compared = compared(libraries, sources)
    return Linked(compared.compile, compared.unknown?.let { unavailable + it }, compared.via)
}

private fun ProjectReader.compared(libraries: ConfigurableFileCollection, sources: List<String>): Linked {
    if (classpaths.isEmpty()) {
        unread.values.firstOrNull()?.let { return Linked(null, it) }
    }
    val held =
        try {
            held(libraries).toSet()
        } catch (failure: Exception) {
            return Linked(null, why(failure))
        }
    val written = outputs.values.toSet()
    val among =
        classpaths
            .filter { (task, files) ->
                held.containsAll(files) &&
                    written.containsAll(held - files.toSet()) &&
                    this.sources[task].orEmpty().any(sources::contains)
            }
            .keys
            .sorted()
    return when (among.size) {
        1 -> Linked(among.single(), null, CLASSPATH)
        0 -> Linked(null, NO_TASK)
        else -> Linked(null, "${among.joinToString(" and ")} $SEVERAL")
    }
}

private const val PROVIDER = "provider"
private const val CLASSPATH = "classpath"
private const val UNAVAILABLE = "the compile task its libraries are made from could not be read on this Gradle"
private const val KOTLIN_COMPILE = "org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile"

internal const val NO_TASK = "no Kotlin compile task of the project compiles against what it resolves types against"

internal const val SEVERAL = "all compile against what it resolves types against"

private fun ProjectReader.detekt(tasks: List<Entry>): Entry {
    val detekt =
        entry(
            "version" to project.extensions.findByName("detekt")?.read<Provider<String>?>("toolVersion")?.orNull,
            "plugins" to declared(project.configurations.findByName("detektPlugins")),
            "tasks" to tasks
        )
    try {
        val first = task(checkNotNull(tasks.first()["name"]) as String)
        detekt["classpath"] = first.read<FileCollection>("detektClasspath").files.map(::rel)
        detekt["pluginClasspath"] = first.read<FileCollection>("pluginClasspath").files.map(::rel)
    } catch (failure: Exception) {
        detekt["unable"] = unable(failure)
    }
    return detekt
}

internal const val CHECKOUT = "<checkout>/"
