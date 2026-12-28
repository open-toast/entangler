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

package com.toasttab.entangler.sync

import groovy.json.JsonOutput
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.tasks.SourceSetContainer
import java.io.File

internal typealias Entry = MutableMap<String, Any?>

internal fun entry(vararg pairs: Pair<String, Any?>): Entry =
    linkedMapOf(*pairs)

internal class Model(
    val project: String,
    val states: Map<String, String>
)

internal class ProjectReader(
    val project: Project,
    val root: String
) {
    val checkout: String = File(root).canonicalPath

    /** Task types by task name, read without creating the tasks. */
    val classes: Map<String, Class<*>> = project.tasks.collectionSchema.elements.associate { it.name to it.publicType.concreteClass }

    /** Task type names keyed by task name. */
    val types: Map<String, String> = classes.mapValues { it.value.name }

    val analysis = linkedMapOf<String, String>()

    val pluginJars = hashMapOf<List<List<String>>, Result<List<String>>>()

    fun read(): Model {
        val detektTasks = detektTasks()
        detektTasks.forEach { analysis[it["name"] as String] = if (it["typed"] == true) "detekt-tr" else "detekt" }
        val lint = lint()
        val states = linkedMapOf<String, String>()
        val spotless = spotless(states)
        val buf = buf()
        val graph = TaskGraph(this)
        detektTasks.forEach { it["checked"] = it["name"] in graph.checked }
        lint?.let { it.model["variants"] = it.followed(graph) }
        val reported =
            entry(
                "path" to project.path,
                "dir" to rel(project.projectDir),
                "script" to project.buildFile.takeIf { it.exists() }?.let(::rel),
                "sets" to File(project.projectDir, "src").list().orEmpty().sorted(),
                "included" to if (project.path == ":") project.gradle.includedBuilds.map { rel(it.projectDir) } else emptyList(),
                "detekt" to detektTasks.takeIf { it.isNotEmpty() }?.let(::detekt),
                "lint" to lint?.model,
                "spotless" to spotless,
                "buf" to buf,
                "offers" to offers(lint?.usual.orEmpty()),
                "classes" to classes(),
                "tasks" to graph.tasks,
                "umbrellas" to graph.umbrellas
            )
        return Model(JsonOutput.toJson(reported), states)
    }

    /** Returns the path to [file] relative to the checkout, or its absolute path if it's outside the checkout. */
    fun rel(file: File): String {
        val path = file.canonicalPath
        return when {
            path == checkout -> ""
            path.startsWith(checkout + File.separator) -> path.substring(checkout.length + 1)
            else -> path
        }
    }

    fun task(name: String): Task =
        project.tasks.named(name).get()

    /**
     * Lists the dependencies declared by [configuration] without resolving them. Lists files by path, projects as `project:<path>`
     * and other dependencies by coordinate.
     */
    fun declared(configuration: Configuration?): List<String> =
        configuration?.dependencies.orEmpty().flatMap { dependency ->
            when (dependency) {
                is FileCollectionDependency -> dependency.files.files.map(::rel)
                is ProjectDependency -> listOf("project:${dependency.path}")
                else -> listOf("${dependency.group}:${dependency.name}:${dependency.version}")
            }
        }

    fun unable(failure: Exception): String {
        if (project.gradle.startParameter.isOffline) {
            throw failure
        }
        return failure.toString().lineSequence().first().take(UNABLE_LENGTH)
    }

    private fun offers(usual: List<String>): List<List<String>> =
        project.configurations.names
            .filter { it == "apiElements" || it.endsWith("ApiElements") }
            .map(project.configurations::getByName)
            .filter { it.isCanBeConsumed && !it.isCanBeResolved && it.outgoing.capabilities.isEmpty() }
            .map { elements ->
                val byType = (
                    elements.outgoing.artifacts + elements.outgoing.variants.flatMap {
                        it.artifacts
                    }
                    ).groupBy({ it.type }, { rel(it.file) })
                val android = byType["android-classes-jar"].orEmpty()
                elements.name to (if (android.isEmpty()) byType["jar"].orEmpty() else android + byType["r-class-jar"].orEmpty()).distinct()
            }
            .filter { (_, jars) -> jars.isNotEmpty() }
            .sortedWith(compareBy({ (name, _) -> if (usual.any { name.lowercase().startsWith(it.lowercase()) }) 0 else 1 }, { it.first }))
            .map { it.second }

    private fun classes(): List<String> =
        try {
            (project.extensions.findByName("sourceSets") as? SourceSetContainer)?.findByName("main")?.output?.classesDirs?.files?.map(::rel)
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
}

private const val UNABLE_LENGTH = 300
