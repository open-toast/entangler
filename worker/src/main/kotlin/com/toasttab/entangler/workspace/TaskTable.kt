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

import com.toasttab.entangler.Roster
import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.StepState
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.isResource

internal class TaskTable(
    private val projects: Collection<ProjectWiring>,
    states: Collection<StepState>,
    private val roster: Roster,
) {
    val covered: Map<String, Set<String>>
    private val counts = mutableMapOf<String, Int>()
    private val reads: Map<String, List<Tree>>
    private val formatted: Collection<Tree>
    private val directories = projects.map { it.dir }

    init {
        val umbrellas = projects.flatMapTo(mutableSetOf()) { it.umbrellas }
        val analyzers = mutableMapOf<String, MutableSet<String>>()
        for (project in projects) {
            val unable =
                setOfNotNull(
                    DETEKT.takeIf { project.detekt?.alike(typed = false) == false },
                    DETEKT_TYPED.takeIf { project.detekt?.alike(typed = true) == false || project.lint == null },
                )
            for ((name, runs) in project.tasks) {
                if (name !in umbrellas && runs.none(unable::contains)) {
                    counts.merge(name, 1, Int::plus)
                    analyzers.getOrPut(name) { sortedSetOf() } += runs
                }
            }
        }
        covered = analyzers
        val everything = Patterns(emptyList(), emptyList())
        val files = mutableMapOf<String, MutableSet<String>>()

        fun note(analyzer: String, paths: List<String>) {
            files.getOrPut(analyzer) { sortedSetOf() } += paths
        }
        val unread = mutableMapOf<Pair<String, Patterns>, Tree>()
        val read = mutableMapOf<Pair<String, Patterns>, Tree>()
        val bufSettings = Patterns(BUF_SETTINGS.map { "**/$it" }, emptyList())
        val settings = mutableListOf<Tree>()
        for (project in projects) {
            project.detekt?.let { detekt ->
                for ((analyzer, tasks) in listOf(DETEKT to detekt.plain, DETEKT_TYPED to detekt.typed)) {
                    note(analyzer, tasks.flatMap { it.configs + listOfNotNull(it.baseline) } + detekt.plugins.mapNotNull(::sourceOf))
                }
            }
            project.lint?.let { note(LINT, listOfNotNull(it.config, it.baseline) + it.checks.mapNotNull(::sourceOf)) }
            for (format in project.spotless?.formats.orEmpty()) {
                format.targets.forEach { (if (format.unable != null) unread else read).putIfAbsent(it.path to it.patterns, it) }
            }
            project.buf?.let { buf ->
                settings += Tree(buf.dir, bufSettings)
                note(BUF, listOfNotNull(buf.config?.takeIf { !it.startsWith('/') }))
            }
        }
        note(SPOTLESS, states.flatMap { it.local }.map { sourceOf(it) ?: it })
        reads =
            files.mapValues { (analyzer, paths) ->
                paths.map { Tree(it, everything) } +
                    when (analyzer) {
                        SPOTLESS -> unread.values
                        BUF -> settings
                        else -> emptyList()
                    }
            }
        formatted = read.values
    }

    fun common(): List<String> =
        ANALYZERS.flatMap { analyzer ->
            val names = covered.filterValues { analyzer in it }.keys
            val most = names.maxOfOrNull(counts::getValue) ?: 0
            names.filter {
                counts.getValue(it) * 2 >= most
            }.sortedWith(compareBy({ -counts.getValue(it) }, { it.length }, { it })).take(COMMON_PER_ANALYZER)
        }.distinct()

    fun alsoReads(analyzers: Set<String>, files: List<String>): String? {
        val trees = analyzers.flatMap { reads[it].orEmpty() }
        val suffixes = if (LINT in analyzers) LINT_ALSO_READS else emptyList()
        val others = if (SPOTLESS in analyzers) formatted else emptyList()
        return files.firstOrNull { file ->
            (suffixes.any(file::endsWith) && file.substringAfterLast('/') !in PROJECT_SCRIPTS && !isResource(file)) ||
                (LINT in analyzers && isBinaryResource(file)) ||
                trees.any { it.covers(file) } ||
                (!isSource(file) && others.any { it.covers(file) })
        }
    }

    fun exceptions(): List<String> =
        covered.values.flatten().distinct().mapNotNull { roster.of(it)?.standIn?.exception }

    fun judgedBeyond(analyzer: String, name: String, asked: Collection<String>, files: List<String>): String? =
        projects.firstOrNull { project ->
            roster.of(analyzer)?.standIn?.judgesDependencies(project) == true &&
                project.tasks[name].orEmpty().contains(analyzer) &&
                asked.any { it == name || ":${it.trimStart(':')}" == "${project.path.trimEnd(':')}:$name" } &&
                files.any { file -> directories.filter { it.isEmpty() || file.startsWith("$it/") }.maxByOrNull { it.length } != project.dir }
        }?.path

    private fun sourceOf(artifact: String): String? =
        artifact.takeIf { it.endsWith(".jar") && "/build/" in it }?.substringBefore("/build/")
}

private val ANALYZERS = listOf(SPOTLESS, DETEKT, DETEKT_TYPED, LINT, BUF)
private const val COMMON_PER_ANALYZER = 4

private val LINT_ALSO_READS = listOf(".java", ".xml", ".toml", ".gradle", ".gradle.kts")
