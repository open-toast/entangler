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

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.Roster
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.StepState
import com.toasttab.entangler.analyzer.api.Synced
import java.time.Instant

internal data class ResolvedTool(
    val name: String,
    val version: String?,
    val jars: List<String>,
    val unable: String?
)

internal class Follow(
    val tool: String,
    val version: String,
    val catalog: String,
    val key: String
)

internal class BuildModel(
    val follows: List<Follow>,
    val states: Map<String, StepState>,
    entries: List<ProjectWiring>
) {
    private val byDir: Map<String, List<ProjectWiring>> = entries.sortedByDescending { it.synced }.groupBy { it.dir }
    val synced: Instant = entries.maxOfOrNull { it.synced } ?: Instant.EPOCH
    val included: List<String> = entries.firstOrNull { it.path == ":" }?.included.orEmpty()

    fun at(dir: String): List<ProjectWiring> =
        byDir[dir].orEmpty()

    fun latest(): List<ProjectWiring> =
        byDir.values.map { it.first() }
}

internal class Wiring(
    val models: List<BuildModel>,
    val unsynced: List<String>,
    private val roster: Roster,
    private val scriptHash: (String) -> String,
    private val modified: (String) -> Instant,
) : Synced {
    private val holders = Fresh<String, List<ProjectWiring>>(FRESH)

    private val projects by lazy { models.flatMap { it.latest() } }

    val tasks: TaskTable by lazy { TaskTable(projects, models.flatMap { it.states.values }, roster) }

    override fun <T : Any> nearest(relPath: String, pick: (ProjectWiring) -> T?): T? =
        holding(relPath).firstNotNullOfOrNull(pick)

    override fun state(id: String): StepState? =
        models.firstNotNullOfOrNull { it.states[id] }

    override fun owner(relPath: String): ProjectWiring? =
        holding(relPath).firstOrNull()

    fun outdated(relPath: String, nearest: String?): List<Pair<String, String>> {
        val reasons = unsynced.filter {
            it.isEmpty() || relPath.startsWith("$it/")
        }.map { it to "its build logic has no synced model" }.toMutableList()
        val owner = owner(relPath) ?: return reasons
        if (owner.scriptHash != hashOf(owner)) {
            reasons += owner.build to "${owner.script ?: owner.dir} changed since it was synced"
        }
        if (owner.script != null && owner.lint != null) {
            val script = modified(owner.script)
            if (owner.lint.models.any { modified("$it/$MODEL_MARKER").let { written -> written > owner.synced && script > written } }) {
                reasons += owner.build to "${owner.script} was written again after a build made its lint model"
            }
        }
        val set = sourceSet(relPath, owner.dir)
        if (owner.sets != null && set != null && set !in owner.sets) {
            reasons += owner.build to "${owner.dir}/src/$set was added since it was synced"
        }
        if (nearest != null && nearest != owner.dir) {
            val decide = BUILD_SCRIPTS.map { "$nearest/$it" } + SETTINGS.map { inBuild(owner.build, it) }
            if (decide.any { modified(it) > owner.synced }) {
                reasons += owner.build to "$nearest is not synced"
            }
        }
        return reasons.distinctBy { it.first }
    }

    fun at(dir: String): ProjectWiring? =
        models.firstNotNullOfOrNull { current(it, dir) }

    fun tools(): List<ResolvedTool> =
        projects.flatMap { project ->
            val detekt = project.detekt
            listOfNotNull(
                detekt?.let { ResolvedTool(DETEKT, it.version, it.classpath, it.unable) },
                detekt?.pluginClasspath?.takeIf { it.isNotEmpty() }?.let { ResolvedTool(DETEKT_RULES, null, it, null) },
                project.lint?.let { ResolvedTool(LINT, it.runs, it.classpath, it.unable) },
            )
        }.distinct().sortedWith(compareBy({ it.name }, { it.version.orEmpty() }))

    fun artifacts(): Set<String> =
        (
            projects.flatMap { it.detekt?.plugins.orEmpty() + it.lint?.checks.orEmpty() } +
                models.flatMap { it.states.values }.flatMap { it.local }
            )
            .filterTo(sortedSetOf()) { it.endsWith(".jar") && !it.startsWith('/') }

    private fun holding(relPath: String): List<ProjectWiring> =
        holders.get(relPath.substringBeforeLast('/', "")) { start ->
            generateSequence(start) {
                if (it.isEmpty()) null else it.substringBeforeLast('/', "")
            }.flatMap { dir -> models.asSequence().mapNotNull { current(it, dir) } }.toList()
        }

    private fun current(model: BuildModel, dir: String): ProjectWiring? {
        val synced = model.at(dir)
        return synced.firstOrNull { it.scriptHash == hashOf(it) } ?: synced.firstOrNull()
    }

    private fun hashOf(project: ProjectWiring): String =
        project.script?.let(scriptHash) ?: NO_SCRIPT
}

internal const val NO_SCRIPT = "none"
internal val BUILD_SCRIPTS = listOf("build.gradle", "build.gradle.kts")
internal val SETTINGS = listOf("settings.gradle", "settings.gradle.kts")

internal val PROJECT_SCRIPTS = BUILD_SCRIPTS + SETTINGS
internal const val SPOTLESS = "spotless"
internal const val DETEKT = "detekt"

internal const val DETEKT_RULES = "detekt rules"

internal const val DETEKT_TYPED = "detekt-tr"
internal const val LINT = "lint"
internal const val BUF = "buf"

internal val BUF_SETTINGS = listOf("buf.yaml", "buf.work.yaml", "buf.lock")

private fun sourceSet(relPath: String, dir: String): String? =
    relPath.removePrefix(if (dir.isEmpty()) "" else "$dir/").split('/').takeIf { it.size > 2 && it.first() == "src" }?.get(1)

internal const val MODEL_MARKER = "module.xml"

internal fun inBuild(build: String, path: String): String =
    if (build.isEmpty()) path else "$build/$path"
