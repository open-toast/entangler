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

    /** Returns true if the directory-relative [path] matches the includes and none of the excludes. */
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

/**
 * Files a Gradle task reads, either the file at [path] or the files under that directory that match [patterns].
 *
 * @property listed Whether the build selected this file at configuration time from a list that depends on which files are
 *     in the checkout.
 */
class Tree(
    val path: String,
    val patterns: Patterns,
    val listed: Boolean = false,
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

    /** Returns true if this tree contains [relPath]. */
    fun covers(relPath: String): Boolean =
        inside(relPath) != null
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

/**
 * Differences between the compile classpaths of a project's variants.
 *
 * @property from the baseline variant, named as in the build's configurations
 * @property kinds classpath differences for main sources (`main`) and unit tests (`test`), keyed by variant name
 *     within each group. Each group includes only variants whose classpath differs from the baseline.
 */
class VariantsApart(
    val from: String,
    val kinds: Map<String, Map<String, Apart>>
) {
    /** Variants whose compile classpaths differ from the default variant's. */
    val variants: List<String> = kinds.values.flatMap { it.keys }.distinct()
}

/**
 * A project task that generates a resource class.
 *
 * @property task the task name
 * @property variant the build's name for the variant whose resource class the task generates
 * @property transitive whether the class includes resources from the project's dependencies
 */
class ResourceTask(
    val task: String,
    val variant: String,
    val transitive: Boolean
)

/**
 * The project's compile classpaths.
 *
 * @property models lint model output paths relative to the checkout, with the default variant first
 * @property libraries current compile dependencies by source set kind where lint models are missing or stale. Includes `main`
 *     and `test` if the build script is newer than the models, and `androidTest` and `screenshotTest` if the project has those
 *     sources. Each entry is a jar path or `project:<path>` for another project in the build.
 * @property apart differences between variants' compile classpaths, or null if the sync found none
 * @property writers names of tasks that write lint models, with the default variant's tasks first. Empty if the sync omitted
 *     them.
 * @property resources task that generates each resource class, keyed by the output jar's path relative to the checkout. Empty
 *     if the sync omitted these tasks.
 */
class CompileWiring(
    val models: List<String>,
    val libraries: Map<String, List<String>>,
    val apart: VariantsApart?,
    val writers: List<String>,
    val resources: Map<String, ResourceTask> = emptyMap(),
) {
    /**
     * Returns the task that writes the lint model for [sources], a project-relative source set directory such as
     * `src/androidTest`, or null if the sync reported no matching task.
     *
     * Android Gradle plugin 9.5.1 names the task for a variant's main sources `generate<Variant>LintModel`. It inserts
     * `UnitTest`, `AndroidTest` or `TestFixtures` before `LintModel` for unit tests, instrumented tests or test fixtures,
     * respectively. Other test source sets have no lint model task.
     */
    fun writer(sources: String): String? {
        val set = sources.removePrefix("src/")
        val kind =
            when {
                set.startsWith("androidTest") -> "AndroidTest"
                set.startsWith("testFixtures") -> "TestFixtures"
                set.startsWith("test") -> "UnitTest"
                unmodeled(set) -> return null
                else -> ""
            }
        return writers.firstOrNull { task ->
            val named = task.removeSuffix(LINT_MODEL)
            named != task && named.endsWith(kind) && TESTS.none { it != kind && named.endsWith(it) }
        }
    }

    /**
     * Returns whether the source set at [sources], a project-relative directory, uses the main lint model. Returns null for
     * a source set with its own model. For tests without a model, returns true if the sync found a compile classpath named
     * for the source set and false otherwise.
     */
    fun borrowed(sources: String): Boolean? {
        val set = sources.removePrefix("src/")
        if (MODELED_TESTS.any(set::startsWith) || !unmodeled(set)) {
            return null
        }
        return libraries.keys.any { it !in MODELED && set.startsWith(it) }
    }

    private fun unmodeled(set: String): Boolean =
        "Test" in set
}

private val TESTS = listOf("AndroidTest", "UnitTest", "TestFixtures")
private val MODELED_TESTS = listOf("androidTest", "testFixtures", "test")
private val MODELED = setOf("main", "test")
private const val LINT_MODEL = "LintModel"

/**
 * A Gradle project's static analysis configuration as reported during sync.
 *
 * @property build build directory relative to the checkout, or an empty string for the build at the checkout root
 * @property path project path within the build, such as `:app`
 * @property dir project directory relative to the checkout, or an empty string for a project at the checkout root
 * @property scriptHash hash of the build script's contents at sync time
 * @property sets source set names from the directories under `src` at sync time, or null if the sync omitted them. Some builds
 *     create tasks for a source set only once it exists.
 * @property synced time the project reported its configuration
 * @property included directories of builds included by this project's build. Paths inside the checkout are relative to its
 *     root.
 * @property compile compile classpath information, or null if the Android Gradle plugin writes no lint model for this project
 * @property offers jars other projects compile against, grouped by variant with the default variant first
 * @property classes directories where a JVM project writes its compiled main classes
 * @property tasks tasks that run only analyzers, mapped to the analyzers each runs
 * @property umbrellas tasks that run analyzers alongside other work
 * @property compiles names of tasks that compile Kotlin or Java sources for a source set. Empty if the sync omitted them.
 * @property generates names of tasks that use annotation processing to generate sources for a source set. Empty if the sync
 *     omitted them.
 * @property builders task path for each jar the project offers, keyed by jar. Empty if the sync omitted these paths.
 * @property friends files whose internal declarations are visible to each Kotlin compile task, keyed by task name. Paths inside
 *     the checkout are relative to its root. Null if the sync omitted this information.
 * @property fixtures test fixture jars for other projects, grouped by variant with the default variant first. Empty if the sync
 *     omitted them.
 * @property sources source directories and individual files outside those directories, keyed by Kotlin compile task name. Paths
 *     inside the checkout are relative to its root. Null if the sync omitted this information.
 * @property classpaths compile classpaths by Kotlin compile task name, in each task's classpath order. Paths inside the
 *     checkout are relative to its root. Empty if the sync omitted them.
 * @property outputs class output directories relative to the checkout, keyed by compile task name. Empty if the sync omitted
 *     them.
 * @property unread reason the sync couldn't read each classpath, keyed by Kotlin compile task name. Each value is Gradle's
 *     error message or, for every task in an online sync, [UNREAD_ONLINE].
 * @property awaited file the build must write before a sync can read each classpath, keyed by Kotlin compile task name. Paths
 *     inside the checkout are relative to its root.
 * @property unvisited first reason the sync fell back to resolving a Kotlin compile classpath as a whole through Gradle, or
 *     null if it read every classpath one file set at a time. When reading by file set, the sync marks a task's classpath as
 *     unread if the build hasn't produced a file it depends on.
 * @property began start time of the sync that collected this project's configuration, or [synced] if the sync omitted the start
 *     time. Gradle didn't have files created since then when it configured the project.
 */
class ProjectWiring(
    val build: String,
    val path: String,
    val dir: String,
    val script: String?,
    val scriptHash: String,
    val sets: List<String>?,
    val synced: Instant,
    val included: List<String>,
    val compile: CompileWiring?,
    private val sections: Map<String, Any>,
    val offers: List<List<String>>,
    val classes: List<String>,
    val tasks: Map<String, Set<String>>,
    val umbrellas: Set<String>,
    val compiles: List<String>,
    val generates: List<String>,
    val builders: Map<String, String> = emptyMap(),
    val friends: Map<String, List<String>>? = null,
    val fixtures: List<List<String>> = emptyList(),
    val sources: Map<String, List<String>>? = null,
    val classpaths: Map<String, List<String>> = emptyMap(),
    val outputs: Map<String, String> = emptyMap(),
    val unread: Map<String, String> = emptyMap(),
    val awaited: Map<String, String> = emptyMap(),
    val unvisited: String? = null,
    val began: Instant = synced,
) {
    /**
     * Returns the names of Kotlin compile tasks in this project whose source directories contain [relPath] and whose
     * classpaths the sync recorded, sorted by name.
     */
    fun compiling(relPath: String): List<String> =
        sources
            .orEmpty()
            .filter { (task, directories) -> task in classpaths && directories.any { relPath.startsWith("$it/") } }
            .keys
            .sorted()

    /**
     * Returns a Kotlin compile task's name and the reason the sync couldn't read its classpath. Picks the first task by
     * name among those that compile [relPath] and have unread classpaths, or returns null if there are none.
     */
    fun unread(relPath: String): Pair<String, String>? =
        unread.entries
            .filter { (task, _) -> sources?.get(task).orEmpty().any { relPath.startsWith("$it/") } }
            .minByOrNull { it.key }
            ?.toPair()

    /**
     * Returns a Kotlin compile task's name and the path the build must write before the sync can read its classpath. Picks
     * the first task by name among those that compile [relPath] and are waiting for a file, or returns null if there are
     * none.
     */
    fun awaited(relPath: String): Pair<String, String>? =
        awaited.entries
            .filter { (task, _) -> sources?.get(task).orEmpty().any { relPath.startsWith("$it/") } }
            .minByOrNull { it.key }
            ?.toPair()

    /** The suffix that identifies the build in task descriptions, or an empty string for the checkout's own build. */
    val elsewhere: String = if (build.isEmpty()) "" else " in the build at $build"

    /** Returns the path of [task] in this project. For projects outside the checkout's own build, the result includes the build location. */
    fun named(task: String): String =
        "${path.trimEnd(':')}:$task$elsewhere"

    /** Returns the first section's description of an analyzer input the project sync missed for [relPath], or null if no section reports one. */
    fun lacks(relPath: String): String? =
        sections.values.firstNotNullOfOrNull { (it as? Dated)?.lacks(relPath) }

    /** Returns the project section parsed by the [SectionParser] with ID [id], or null if the project reported no such section. */
    fun section(id: String): Any? =
        sections[id]
}

/** The reason [ProjectWiring.unread] reports for each Kotlin compile task when an online sync skips all classpaths. */
const val UNREAD_ONLINE = "the sync ran online"
