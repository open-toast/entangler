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
import com.toasttab.entangler.Spans
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.ResolvedTool
import com.toasttab.entangler.analyzer.api.Synced
import java.nio.file.Path
import java.time.Instant

internal class Follow(
    val tool: String,
    val version: String,
    val catalog: String,
    val key: String
)

internal class BuildModel(
    val follows: List<Follow>,
    val shared: Map<String, Map<String, Any>>,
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
    spans: Spans,
    val models: List<BuildModel>,
    val unsynced: List<String>,
    private val roster: Roster,
    override val unlisted: Boolean,
    private val scriptHash: (String) -> String,
    private val modified: (String) -> Instant,
) : Synced {
    constructor(
        spans: Spans,
        models: List<BuildModel>,
        unsynced: List<String>,
        roster: Roster,
        scriptHash: (String) -> String,
        modified: (String) -> Instant,
    ) : this(spans, models, unsynced, roster, false, scriptHash, modified)

    private val holders = Fresh<String, List<ProjectWiring>>(spans, FRESH)

    private val projects by lazy { models.flatMap { it.latest() } }

    private val reported by lazy {
        Reported(projects, models.flatMap { it.shared.entries }.groupBy({ it.key }, { it.value.values }).mapValues { it.value.flatten() })
    }

    val tasks: TaskTable by lazy { TaskTable(reported, roster) }

    override fun <T : Any> nearest(relPath: String, pick: (ProjectWiring) -> T?): T? =
        holding(relPath).firstNotNullOfOrNull(pick)

    override fun shared(section: String, id: String): Any? =
        models.firstNotNullOfOrNull { it.shared[section]?.get(id) }

    override fun owner(relPath: String): ProjectWiring? =
        holding(relPath).firstOrNull()

    override fun reads(relPath: String, changed: String): Boolean =
        above(relPath).any { dir -> models.any { model -> model.at(dir).any { it.script == changed } } }

    fun resyncs(relPath: String, changed: String): Boolean {
        val name = changed.substringAfterLast('/')
        val file = Path.of(changed).normalize()
        return reads(relPath, changed) ||
            name == MODEL_MARKER ||
            SYNC_ENDINGS.any(name::endsWith) ||
            BUILD_SOURCES in changed.split('/') ||
            models.any { model -> model.included.any { !it.startsWith('/') && file.startsWith(Path.of(it).normalize()) } } ||
            models.any { model -> model.follows.any { it.catalog == changed } } ||
            above(relPath).any { dir -> models.any { model -> model.at(dir).any { changed in it.awaited.values } } }
    }

    fun outdated(relPath: String, nearest: String?): List<Pair<String, String>> {
        val reasons =
            unsynced
                .filter {
                    it.isEmpty() || relPath.startsWith("$it/")
                }
                .map { it to NO_MODEL }
                .toMutableList()
        val owner = owner(relPath) ?: return reasons
        if (owner.scriptHash != hashOf(owner)) {
            reasons += owner.build to "${owner.script ?: owner.dir} changed since it was synced"
        }
        if (owner.script != null && owner.compile != null) {
            val script = modified(owner.script)
            if (owner.compile.models.any { modified("$it/$MODEL_MARKER").let { written -> written > owner.synced && script > written } }) {
                reasons += owner.build to "${owner.script} was written again after a build made its lint model"
            }
        }
        owner.awaited(relPath)?.takeIf { (_, file) -> modified(file) > Instant.EPOCH }?.let { (task, file) ->
            reasons += owner.build to "$file was written since the sync, which could not say what $task compiles against without it"
        }
        owner.lacks(relPath)?.let { reasons += owner.build to "${owner.script ?: owner.dir} was synced by a worker that did not read $it" }
        val set = sourceSet(relPath, owner.dir)
        if (owner.sets != null && set != null && set !in owner.sets && modified("${owner.dir}/src/$set") > Instant.EPOCH) {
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

    fun rescripted(relPath: String): String? =
        owner(relPath)?.takeIf { it.scriptHash != hashOf(it) }?.script

    fun at(dir: String): ProjectWiring? =
        models.firstNotNullOfOrNull { current(it, dir) }

    fun tools(): List<ResolvedTool> =
        projects
            .flatMap { project -> roster.analyzers.flatMap { it.tooling.tools(project) } }
            .distinct()
            .sortedWith(compareBy({ it.name }, { it.version.orEmpty() }))

    fun artifacts(): Set<String> =
        roster.analyzers.flatMap { it.tooling.artifacts(reported) }.filterTo(sortedSetOf()) { it.endsWith(".jar") && !it.startsWith('/') }

    private fun holding(relPath: String): List<ProjectWiring> =
        holders.get(relPath.substringBeforeLast('/', "")) { start ->
            generateSequence(start) { if (it.isEmpty()) null else it.substringBeforeLast('/', "") }
                .flatMap { dir -> models.asSequence().mapNotNull { current(it, dir) } }
                .toList()
        }

    private fun above(relPath: String): Sequence<String> =
        generateSequence(relPath.substringBeforeLast('/', "")) { if (it.isEmpty()) null else it.substringBeforeLast('/', "") }

    private fun current(model: BuildModel, dir: String): ProjectWiring? {
        val synced = model.at(dir)
        return synced.firstOrNull { it.scriptHash == hashOf(it) } ?: synced.firstOrNull()
    }

    private fun hashOf(project: ProjectWiring): String =
        project.script?.let(scriptHash) ?: NO_SCRIPT
}

internal const val NO_SCRIPT = "none"

internal const val NO_MODEL = "its build logic has no synced model"
internal val BUILD_SCRIPTS = listOf("build.gradle", "build.gradle.kts")
internal val SETTINGS = listOf("settings.gradle", "settings.gradle.kts")

private val SYNC_ENDINGS = listOf(".gradle", ".gradle.kts", ".toml", ".properties")
private const val BUILD_SOURCES = "buildSrc"

private fun sourceSet(relPath: String, dir: String): String? =
    relPath.removePrefix(if (dir.isEmpty()) "" else "$dir/").split('/').takeIf { it.size > 2 && it.first() == "src" }?.get(1)

internal const val MODEL_MARKER = "module.xml"

internal fun inBuild(build: String, path: String): String =
    if (build.isEmpty()) path else "$build/$path"
