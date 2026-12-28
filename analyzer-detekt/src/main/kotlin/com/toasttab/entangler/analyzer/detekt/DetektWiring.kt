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

import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.bool
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.obj
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.strings
import kotlinx.serialization.json.JsonObject

class DetektTask(
    val name: String,
    val typed: Boolean,
    val checked: Boolean,
    val configs: List<String>,
    val baseline: String?,
    val buildUponDefaultConfig: Boolean,
    val jvmTarget: String?,
    val compiler: CompilerSettings?,
    private val sources: List<Tree>,
    private val patterns: Patterns,
) {
    fun covers(relPath: String): Boolean =
        sources.any { tree -> tree.inside(relPath)?.let(patterns::allow) == true }

    fun configuredLike(other: DetektTask): Boolean =
        configs == other.configs && baseline == other.baseline && buildUponDefaultConfig == other.buildUponDefaultConfig
}

data class CompilerSettings(
    val languageVersion: String?,
    val apiVersion: String?,
    val arguments: List<String>,
    val plugins: List<String>,
    val pluginOptions: List<String>,
    val unable: String?,
) {
    companion object {
        const val CHECKOUT = "<checkout>/"
    }
}

class DetektWiring(
    val version: String?,
    val plugins: List<String>,
    val classpath: List<String>,
    val pluginClasspath: List<String>,
    val unable: String?,
    tasks: List<DetektTask>
) {
    private val untyped = tasks.filter { !it.typed }.sortedBy { it.name }
    val plain: List<DetektTask> = untyped.filter { it.checked }.ifEmpty { untyped }
    val typed: List<DetektTask> = tasks.filter { it.typed && (it.checked || untyped.none(it::configuredLike)) }.sortedBy { it.name }

    fun task(relPath: String, typed: Boolean): DetektTask? =
        tasks(typed).firstOrNull { it.covers(relPath) }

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

    override fun project(section: JsonObject, sharing: Sharing): DetektWiring =
        DetektWiring(
            version = section.str("version"),
            plugins = sharing.texts(section.strings("plugins")),
            classpath = sharing.jars(section.strings("classpath")),
            pluginClasspath = sharing.jars(section.strings("pluginClasspath")),
            unable = section.str("unable"),
            tasks =
            section.list("tasks").filterIsInstance<JsonObject>().map { task ->
                DetektTask(
                    name = sharing.text(task.str("name").orEmpty()),
                    typed = task.bool("typed"),
                    checked = task.bool("checked"),
                    configs = sharing.texts(task.strings("configs")),
                    baseline = task.str("baseline")?.let(sharing::text),
                    buildUponDefaultConfig = task.bool("buildUponDefaultConfig"),
                    jvmTarget = task.str("jvmTarget")?.let(sharing::text),
                    compiler = task.obj("compiler")?.let { compiler(it, sharing) },
                    sources = sharing.trees(task, "sources"),
                    patterns = sharing.patterns(task),
                )
            },
        )

    private fun compiler(source: JsonObject, sharing: Sharing): CompilerSettings {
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
        return sharing.same(settings) { it.copy(plugins = sharing.jars(it.plugins)) }
    }
}
