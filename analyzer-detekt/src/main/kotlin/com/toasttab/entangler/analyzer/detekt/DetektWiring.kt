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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.Dated
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.TreeReport
import com.toasttab.entangler.analyzer.api.reported
import com.toasttab.entangler.serialization.SkippedByGeneratedSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path

/**
 * A project's detekt task. Paths are relative to the checkout.
 *
 * @property name the task's name
 * @property typed whether the task uses type resolution
 * @property checked whether the project's `check` task runs this task
 * @property configs configuration files the task reads
 * @property baseline the baseline whose findings the task excludes, or null if there's no baseline
 * @property buildUponDefaultConfig whether the task extends detekt's default configuration
 * @property jvmTarget the JVM target for type resolution, or null for detekt's default
 * @property compiler compiler settings from the Kotlin compile task for the same sources, or null if the sync didn't report
 *     them
 * @property compile the name of the Kotlin compile task whose classpath matches the one detekt uses for type resolution, as
 *     determined from the task configuration, or null if the sync found none
 * @property unknown why the sync found no matching compile task, or null if it found one or the worker didn't look
 */
class DetektTask(
    val name: String,
    val typed: Boolean,
    val checked: Boolean,
    val configs: List<String>,
    val baseline: String?,
    val buildUponDefaultConfig: Boolean,
    val jvmTarget: String?,
    val compiler: CompilerSettings?,
    val compile: String?,
    val unknown: String?,
    private val sources: List<Tree>,
    private val patterns: Patterns,
) {
    /** Returns true if the task reads the file at [relPath]. */
    fun covers(relPath: String): Boolean =
        sources.any { tree -> tree.inside(relPath)?.let(patterns::allow) == true }

    /**
     * Returns the Kotlin files the task reads in the checkout at [root]. For a given path, [written] lists every file at
     * or below it with its last modification time.
     */
    fun files(root: Path, written: (Path) -> List<Pair<Path, Long>>): List<Path> =
        sources
            .flatMap { tree -> written(root.resolve(tree.path)).map { it.first } }
            .distinct()
            .filter { it.toString().endsWith(KOTLIN) && covers(root.relativize(it).toString()) }

    /**
     * Returns true if the task may read [relPath] even though the sync missed it. The build must have listed inputs at
     * configuration time and the file name must match the task's patterns.
     */
    fun mayRead(relPath: String): Boolean =
        lists && patterns.allow(relPath.substringAfterLast('/'))

    /** Whether the build listed any of this task's inputs at configuration time. */
    val lists: Boolean
        get() = sources.any { it.listed }

    /** Returns true if this task and [other] have the same settings, ignoring their inputs. */
    fun configuredLike(other: DetektTask): Boolean =
        configs == other.configs && baseline == other.baseline && buildUponDefaultConfig == other.buildUponDefaultConfig
}

/**
 * Compiler settings from a Kotlin compile task, excluding its classpath and JVM target.
 *
 * @property languageVersion the Kotlin language version. Both this setting and [apiVersion] use null for the compiler's
 *     default.
 * @property arguments compiler arguments, including opt-ins and explicit API mode
 * @property plugins compiler plugin jars as reported by the sync
 * @property pluginOptions options in the form `plugin:<plugin id>:<key>=<value>`. Paths inside the checkout start with
 *     [CHECKOUT].
 * @property unable why Gradle couldn't resolve the plugins, or null if it resolved them
 */
data class CompilerSettings(
    val languageVersion: String?,
    val apiVersion: String?,
    val arguments: List<String>,
    val plugins: List<String>,
    val pluginOptions: List<String>,
    val unable: String?,
) {
    companion object {
        /** A placeholder in plugin options for the checkout directory, including the trailing separator. */
        const val CHECKOUT = "<checkout>/"
    }
}

/**
 * The detekt tasks that represent the checks the build enforces. The plugin also registers a task per source set or variant,
 * but those tasks run only if the build requests them.
 *
 * @property version the detekt version the build runs, or null if the sync found none
 * @property plugins paths for rule jars built in the repository and coordinates for published rules
 * @property classpath detekt runtime jars resolved by Gradle, with checkout-relative paths for jars built in the repository
 *     and Gradle cache paths for downloaded jars
 * @property pluginClasspath additional rule jars resolved the same way
 * @property unable why Gradle couldn't resolve the jars, or null if it resolved them
 */
class DetektWiring(
    val version: String?,
    val plugins: List<String>,
    val classpath: List<String>,
    val pluginClasspath: List<String>,
    val unable: String?,
    tasks: List<DetektTask>
) : Dated {
    private val untyped = tasks.filter { !it.typed }.sortedBy { it.name }

    /** Tasks without type resolution that `check` runs, or all tasks without type resolution if it runs none of them. */
    val plain: List<DetektTask> = untyped.filter { it.checked }.ifEmpty { untyped }

    /**
     * Tasks with type resolution that `check` runs or whose configuration differs from every task without type resolution.
     * Builds use a distinct configuration for tasks they run by name.
     */
    val typed: List<DetektTask> = tasks.filter { it.typed && (it.checked || untyped.none(it::configuredLike)) }.sortedBy { it.name }

    /** Whether the build listed inputs for any of these tasks at configuration time. */
    val lists: Boolean = tasks.any { it.lists }

    private val compiling = tasks.filter { it.typed && it.compile != null }.groupBy { it.compile }

    /**
     * Returns the compiler settings for the Kotlin compile task named [compile] and the JVM target detekt uses for type
     * resolution. Returns null unless exactly one detekt task uses that classpath for type resolution, the sync reported
     * the compiler settings and Gradle resolved the compiler plugins.
     */
    fun compiled(compile: String): Pair<CompilerSettings, String?>? =
        compiling[compile]?.singleOrNull()?.let { task -> task.compiler?.takeIf { it.unable == null }?.let { it to task.jvmTarget } }

    /** Returns the first of the [tasks] that read [relPath], or null if none do. */
    fun task(relPath: String, typed: Boolean): DetektTask? =
        tasks(relPath, typed).firstOrNull()

    /**
     * Returns the tasks that read [relPath], sorted by name. If [typed] is true, selects tasks with type resolution.
     * Otherwise, selects tasks without it. Builds with variants have one task per variant that compiles the file.
     */
    fun tasks(relPath: String, typed: Boolean): List<DetektTask> =
        tasks(typed).filter { it.covers(relPath) }

    /**
     * Returns the first task by name that [may read][DetektTask.mayRead] the file at [relPath], or null if none qualifies. Set [typed]
     * to true for tasks with type resolution or false for tasks without it.
     */
    fun listing(relPath: String, typed: Boolean): DetektTask? =
        tasks(typed).firstOrNull { it.mayRead(relPath) }

    override fun lacks(relPath: String): String? =
        tasks(relPath, true)
            .firstOrNull { it.compile == null && it.unknown == null }
            ?.let { "what ${it.name} resolves types against" }

    /**
     * Returns true if all tasks of the selected kind have the same configuration, so any task covering a file can check it.
     * Selects type-aware tasks when typed is true and plain tasks otherwise.
     */
    fun alike(typed: Boolean): Boolean =
        tasks(typed).let { tasks -> tasks.all { it.configuredLike(tasks.first()) } }

    private fun tasks(typed: Boolean): List<DetektTask> =
        if (typed) this.typed else plain
}

internal val ProjectWiring.detekt: DetektWiring?
    get() = section(DetektSections.id) as DetektWiring?

internal object DetektSections : SectionParser {
    override val id: String = "detekt"

    override fun project(section: JsonObject, sharing: Sharing): DetektWiring {
        val report = section.reported<DetektReport>()
        return DetektWiring(
            version = report.version,
            plugins = sharing.texts(report.plugins),
            classpath = sharing.jars(report.classpath),
            pluginClasspath = sharing.jars(report.pluginClasspath),
            unable = report.unable,
            tasks =
            report.tasks.map { task ->
                DetektTask(
                    name = sharing.text(task.name),
                    typed = task.typed,
                    checked = task.checked,
                    configs = sharing.texts(task.configs),
                    baseline = task.baseline?.let(sharing::text),
                    buildUponDefaultConfig = task.buildUponDefaultConfig,
                    jvmTarget = task.jvmTarget?.let(sharing::text),
                    compiler = task.compiler?.let { compiler(it, sharing) },
                    compile = task.compile?.let(sharing::text),
                    unknown = task.unknown?.let(sharing::text),
                    sources = sharing.trees(task.sources),
                    patterns = sharing.patterns(task.includes, task.excludes),
                )
            },
        )
    }

    private fun compiler(report: CompilerReport, sharing: Sharing): CompilerSettings {
        val optIn = report.optIn.takeIf { it.isNotEmpty() }?.let { listOf("-opt-in", it.joinToString(",")) }.orEmpty()
        val explicitApi = listOfNotNull(report.explicitApi?.let { "-Xexplicit-api=$it" })
        val settings =
            CompilerSettings(
                languageVersion = report.languageVersion,
                apiVersion = report.apiVersion,
                arguments = report.arguments + optIn + explicitApi,
                plugins = report.plugins,
                pluginOptions = report.pluginOptions,
                unable = report.unable,
            )
        return sharing.same(settings) { it.copy(plugins = sharing.jars(it.plugins)) }
    }
}

@Serializable
private class DetektReport @SkippedByGeneratedSerializer constructor() {
    val version: String? = null
    val plugins: List<String> = emptyList()
    val classpath: List<String> = emptyList()
    val pluginClasspath: List<String> = emptyList()
    val unable: String? = null
    val tasks: List<DetektTaskReport> = emptyList()
}

@Serializable
private class DetektTaskReport @SkippedByGeneratedSerializer constructor() {
    val name: String = ""
    val typed: Boolean = false
    val checked: Boolean = false
    val configs: List<String> = emptyList()
    val baseline: String? = null
    val buildUponDefaultConfig: Boolean = false
    val jvmTarget: String? = null
    val compiler: CompilerReport? = null
    val compile: String? = null
    val unknown: String? = null
    val sources: List<TreeReport> = emptyList()
    val includes: List<String> = emptyList()
    val excludes: List<String> = emptyList()
}

@Serializable
private class CompilerReport @SkippedByGeneratedSerializer constructor() {
    val languageVersion: String? = null
    val apiVersion: String? = null
    val arguments: List<String> = emptyList()
    val plugins: List<String> = emptyList()
    val pluginOptions: List<String> = emptyList()
    val unable: String? = null
    val optIn: List<String> = emptyList()
    val explicitApi: String? = null
}
