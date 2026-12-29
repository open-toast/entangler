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

import org.gradle.api.Task
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskCollection
import org.gradle.api.tasks.TaskProvider

internal class Needs(
    val names: List<String>,
    val opaque: Boolean
)

internal fun ProjectReader.needs(owner: Task): Needs {
    val wanted = mutableListOf<String>()
    var opaque = false

    fun flat(value: Any?) {
        when (value) {
            is CharSequence -> wanted += value.toString()

            is Task -> wanted += value.path

            is TaskProvider<*> -> wanted += value.name

            is TaskCollection<*> -> wanted += value.names

            is Provider<*> ->
                try {
                    flat(value.get())
                } catch (_: Exception) {
                    opaque = true
                }

            is Iterable<*> -> value.forEach(::flat)

            else -> opaque = true
        }
    }

    owner.dependsOn.forEach(::flat)
    val named = wanted.map(::local)
    return Needs(named.filterNotNull().distinct(), opaque || named.any { it == null })
}

private fun ProjectReader.local(reference: String): String? {
    if (':' !in reference) {
        return reference
    }
    val owner = if (project.path == ":") "" else project.path
    return reference.substringAfterLast(':').takeIf { reference.substringBeforeLast(':') == owner }
}

/**
 * The paths from lifecycle tasks to analyzers through declared task dependencies. The graph skips the plugins' build tasks to
 * avoid creating them.
 */
class TaskGraph(
    reader: ProjectReader
) {
    private val analysis = reader.analysis
    private val edges = linkedMapOf<String, Needs>()

    /** A map from task names to the analyzers they run. Only tasks that do nothing else are included. */
    val tasks: Map<String, List<String>>

    /** Tasks that run analyzers alongside other work. */
    val umbrellas: List<String>

    /** The direct and transitive dependencies of `check`. */
    val checked: Set<String>

    init {
        val heavy = HEAVY + reader.owned
        for ((name, type) in reader.types) {
            if (name in analysis || name == TASK || heavy.any(type::startsWith)) {
                continue
            }
            try {
                val realized = reader.task(name)
                val needed = reader.needs(realized)
                edges[name] = Needs(needed.names, needed.opaque || realized.actions.isNotEmpty())
            } catch (_: Exception) {
            }
        }
        checked = reachable("check")
        val only = analysis.mapValuesTo(linkedMapOf()) { (_, analyzer) -> listOf(analyzer) }
        val among = mutableListOf<String>()
        for (name in edges.keys) {
            val reached = leaves(name).map(analysis::getValue).distinct()
            if (reached.isNotEmpty() && only(name, mutableSetOf())) {
                only[name] = reached.sorted()
            } else if (reached.isNotEmpty()) {
                among += name
            }
        }
        tasks = only
        umbrellas = among
    }

    private fun reachable(name: String, seen: MutableSet<String> = linkedSetOf()): Set<String> {
        if (seen.add(name)) {
            edges[name]?.names?.forEach { reachable(it, seen) }
        }
        return seen
    }

    /** Returns the analyzer tasks reachable from [name], including the task itself if it runs an analyzer. */
    fun leaves(name: String): Set<String> =
        reachable(name).filterTo(linkedSetOf()) { it in analysis }

    private fun only(name: String, following: MutableSet<String>): Boolean {
        if (name in analysis) {
            return true
        }
        val edge = edges[name]
        if (edge == null || edge.opaque || edge.names.isEmpty() || !following.add(name)) {
            return false
        }
        return edge.names.all { only(it, following) }.also { following.remove(name) }
    }
}

private val HEAVY =
    listOf(
        "com.android.",
        "org.jetbrains.kotlin.",
        "com.google.devtools.ksp.",
        "org.gradle.api.tasks.",
        "org.gradle.jvm.",
        "org.gradle.language.",
        "org.gradle.testing.",
        "org.gradle.api.plugins.",
        "org.gradle.api.publish.",
        "org.gradle.api.reporting.",
        "org.gradle.buildinit.",
        "org.gradle.configuration.",
        "org.gradle.api.internal."
    )
