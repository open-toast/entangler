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

package com.toasttab.entangler.analyzer.api

import java.time.Instant

/** Gradle's Ant-style include and exclude patterns for paths relative to a directory. With no includes, all paths qualify unless excluded. */
class Patterns(
    includes: List<String>,
    excludes: List<String>
) {
    private val included = includes.map(::antRegex)
    private val excluded = excludes.map(::antRegex)

    fun allow(path: String): Boolean =
        (included.isEmpty() || included.any { it.matches(path) }) && excluded.none { it.matches(path) }
}

/**
 * Converts an Ant pattern to a regular expression. `**` matches any number of directories, `*` and `?` match within a single
 * name, and a trailing `/` matches everything below that directory.
 */
fun antRegex(pattern: String): Regex {
    val parts = (if (pattern.endsWith('/')) "$pattern**" else pattern).split('/')
    return Regex(
        buildString {
            parts.forEachIndexed { index, part ->
                val last = index == parts.lastIndex
                if (part == "**") {
                    append(if (last) ".*" else "(?:[^/]+/)*")
                } else {
                    append(part.split('*').joinToString("[^/]*") { name -> name.split('?').joinToString("[^/]") { Regex.escape(it) } })
                    if (!last) {
                        append('/')
                    }
                }
            }
        }
    )
}

class Tree(
    val path: String,
    val patterns: Patterns
) {
    /** Returns [relPath] relative to this tree, or null if the tree doesn't include it. */
    fun inside(relPath: String): String? {
        val inside =
            when {
                relPath == path -> return relPath.substringAfterLast('/')
                path.isEmpty() -> relPath
                relPath.startsWith(path) && relPath[path.length] == '/' -> relPath.substring(path.length + 1)
                else -> return null
            }
        return inside.takeIf(patterns::allow)
    }

    fun covers(relPath: String): Boolean =
        inside(relPath) != null
}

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

/**
 * The differences between a variant's compile classpath and the usual variant's, as resolved during sync. Each
 * repository dependency is listed by `library:<group>:<name>` and the paths to all its jars. Each project in the build
 * is listed as `project:<path>`.
 *
 * @property lacks entries only on the usual variant's classpath
 * @property has entries only on this variant's classpath
 */
class Apart(
    val lacks: List<String>,
    val has: List<String>
)

class VariantsApart(
    val from: String,
    val kinds: Map<String, Map<String, Apart>>
)

class LintWiring(
    val agp: String?,
    val version: String?,
    val checks: List<String>,
    val config: String?,
    val baseline: String?,
    val models: List<String>,
    val libraries: Map<String, List<String>>,
    val apart: VariantsApart?,
    val variants: Map<String, List<String>>,
    val groovy: List<String>,
    val classpath: List<String>,
    val unable: String?,
    val dependencies: Boolean,
)

class SpotlessStep(
    val name: String,
    val state: String
)

class SpotlessFormat(
    val name: String,
    val ending: String,
    val encoding: String,
    val targets: List<Tree>,
    private val excluded: List<Tree>,
    val steps: List<SpotlessStep>,
    val unable: String?,
) {
    fun covers(relPath: String): Boolean =
        targets.any { it.covers(relPath) } && excluded.none { it.covers(relPath) }
}

class SpotlessWiring(
    val lib: List<String>,
    val formats: List<SpotlessFormat>
) {
    fun formats(relPath: String): List<SpotlessFormat> =
        formats.filter { it.covers(relPath) }
}

class StepState(
    val bytes: ByteArray,
    val local: List<String>,
    val fetched: List<String>
)

class BufModule(
    val dir: String,
    val name: String,
    val linted: Boolean
)

class BufWiring(
    val dir: String,
    val exe: String?,
    val config: String?,
    val configHash: String?,
    val formats: Boolean,
    val workspaceFile: Boolean,
    val modules: List<BufModule>,
    val workspace: String?,
    val unable: String?,
) {
    /**
     * Returns the directory the build lints for the protobuf file at [relPath]. In a workspace, this is the containing module with the
     * protobuf plugin. Otherwise it's the project directory. Returns null for other files or paths outside the linted directories.
     */
    fun holder(relPath: String): String? {
        if (!relPath.endsWith(PROTO)) {
            return null
        }
        val directories = if (workspace == null) listOf(dir) else modules.filter { it.linted }.map { it.dir }
        return directories.firstOrNull { it.isEmpty() || relPath.startsWith("$it/") }
    }
}

class ProjectWiring(
    val build: String,
    val path: String,
    val dir: String,
    val script: String?,
    val scriptHash: String,
    val sets: List<String>?,
    val synced: Instant,
    val included: List<String>,
    val detekt: DetektWiring?,
    val lint: LintWiring?,
    val spotless: SpotlessWiring?,
    val buf: BufWiring?,
    val offers: List<List<String>>,
    val classes: List<String>,
    val tasks: Map<String, Set<String>>,
    val umbrellas: Set<String>,
)

private const val PROTO = ".proto"
