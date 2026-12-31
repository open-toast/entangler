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
private const val KOTLIN_COMPILE = "org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile"
private val COMPILE_NAME = Regex("compile(.*)Kotlin(.*)")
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
            val typed = detekt.read<ConfigurableFileCollection>("libraries").from.isNotEmpty()
            val compile = if (typed) compileTask(name) else null
            entry(
                "name" to name,
                "typed" to typed,
                "configs" to detekt.read<FileCollection>("config").files.map(::rel),
                "baseline" to detekt.read<Provider<FileSystemLocation>>("baseline").orNull?.asFile?.let(::rel),
                "buildUponDefaultConfig" to detekt.read<Provider<Boolean>>("buildUponDefaultConfig").getOrElse(false),
                "jvmTarget" to detekt.read<Provider<String>>("jvmTarget").orNull,
                "compiler" to if (typed) compiler(detekt, compile, jars) else null,
                "compile" to compile?.name,
                "sources" to trees(detekt.field("sourceFiles")),
                "includes" to (detekt as PatternFilterable).includes.toList(),
                "excludes" to detekt.excludes.toList()
            )
        }
        .filter { (checkNotNull(it["sources"]) as List<*>).isNotEmpty() }

private fun ProjectReader.compiler(detekt: Task, compile: Task?, jars: PluginJars): Entry {
    val compiler =
        entry(
            "languageVersion" to detekt.readOrNull<Provider<String>>("languageVersion")?.orNull,
            "apiVersion" to detekt.readOrNull<Provider<String>>("apiVersion")?.orNull,
            "arguments" to detekt.readOrNull<Provider<List<String>>>("freeCompilerArgs")?.orNull.orEmpty(),
            "optIn" to detekt.readOrNull<Provider<List<String>>>("optIn")?.orNull.orEmpty(),
            "explicitApi" to detekt.readOrNull<Provider<String>>("explicitApi")?.orNull
        )
    if (compile == null) {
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

private fun ProjectReader.compileTask(name: String): Task? {
    val compilation = name.removePrefix("detekt").lowercase()
    return classes.entries
        .firstOrNull { (task, type) ->
            val named = COMPILE_NAME.matchEntire(task)?.let { (it.groupValues[1] + it.groupValues[2]).lowercase() }
            named != null && (named == compilation || "main$named" == compilation) && implements(type, KOTLIN_COMPILE)
        }
        ?.let { task(it.key) }
}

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
