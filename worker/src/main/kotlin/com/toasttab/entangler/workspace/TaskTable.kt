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
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.Unread

internal class TaskTable(
    reported: Reported,
    private val roster: Roster,
) {
    val covered: Map<String, Set<String>>
    private val projects = reported.projects
    private val counts = mutableMapOf<String, Int>()
    private val unread: Map<String, Unread> by lazy { roster.analyzers.associate { it.id to it.standIn.unread(reported) } }
    private val directories = projects.map { it.dir }

    init {
        val umbrellas = projects.flatMapTo(mutableSetOf()) { it.umbrellas }
        val analyzers = mutableMapOf<String, MutableSet<String>>()
        for (project in projects) {
            for ((name, runs) in project.tasks) {
                if (name !in umbrellas && runs.all { roster.of(it)?.standIn?.able(project) == true }) {
                    counts.merge(name, 1, Int::plus)
                    analyzers.getOrPut(name) { sortedSetOf() } += runs
                }
            }
        }
        covered = analyzers
    }

    fun common(): List<String> =
        roster.analyzers
            .sortedBy { it.rank }
            .flatMap { analyzer ->
                val names = covered.filterValues { analyzer.id in it }.keys
                val most = names.maxOfOrNull(counts::getValue) ?: 0
                names
                    .filter {
                        counts.getValue(it) * 2 >= most
                    }
                    .sortedWith(compareBy({ -counts.getValue(it) }, { it.length }, { it }))
                    .take(COMMON_PER_ANALYZER)
            }
            .distinct()

    fun alsoReads(analyzers: Set<String>, files: List<String>): String? {
        val told = analyzers.mapNotNull(unread::get)
        return files.firstOrNull { file ->
            told.any {
                it.kind(file) ||
                    it.trees.any { tree -> tree.covers(file) } ||
                    (!isSource(file) && it.unseen.any { tree -> tree.covers(file) })
            }
        }
    }

    fun also(): List<String> =
        covered.values.flatten().distinct().mapNotNull { roster.of(it)?.standIn?.also }

    fun exceptions(): List<String> =
        covered.values.flatten().distinct().mapNotNull { roster.of(it)?.standIn?.exception }

    fun judgedBeyond(analyzer: String, name: String, asked: Collection<String>, files: List<String>): String? =
        projects
            .firstOrNull { project ->
                roster.of(analyzer)?.standIn?.judgesDependencies(project) == true &&
                    project.tasks[name].orEmpty().contains(analyzer) &&
                    asked.any { it == name || ":${it.trimStart(':')}" == "${project.path.trimEnd(':')}:$name" } &&
                    files.any { file -> directories.filter { it.isEmpty() || file.startsWith("$it/") }.maxByOrNull { it.length } != project.dir }
            }
            ?.path
}

private const val COMMON_PER_ANALYZER = 4
