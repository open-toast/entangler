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

/**
 * Build data from the last sync of a checkout.
 *
 * @property projects each project as of its last sync
 * @param shared parsed values shared across project sections, grouped by sync reader ID
 */
class Reported(
    val projects: Collection<ProjectWiring>,
    private val shared: Map<String, Collection<Any>>
) {
    /** Returns the values shared across project sections for sync reader [section]. */
    fun shared(section: String): Collection<Any> =
        shared[section].orEmpty()
}

/**
 * Inputs the analyzer's Gradle tasks read but the worker's analyzer skips.
 *
 * @property trees files and directory trees the tasks read
 * @property unseen trees the tasks read in which the analyzer reads only files the worker treats as source
 * @property kind whether the tasks read a file based on its type
 */
class Unread(
    val trees: List<Tree> = emptyList(),
    val unseen: List<Tree> = emptyList(),
    @Suppress("NoDefaultOnInjected") val kind: (String) -> Boolean = { false }
) {
    companion object {
        /** An empty set of unread inputs. The analyzer reads every file the tasks read. */
        val NOTHING = Unread()

        private val EVERYTHING = Patterns(emptyList(), emptyList())

        /** Returns a tree for each distinct path in [paths], with no file filters. */
        fun files(paths: Collection<String>): List<Tree> =
            paths.distinct().map { Tree(it, EVERYTHING) }
    }
}

/**
 * A tool resolved by a project's build.
 *
 * @property name the tool's name in the model
 * @property version the resolved version, or null if the sync found none
 * @property jars jars the tool runs from, as reported by the sync
 * @property unable why Gradle couldn't resolve the jars, or null if it succeeded
 */
data class ResolvedTool(
    val name: String,
    val version: String?,
    val jars: List<String>,
    val unable: String?
)

/**
 * A version the build uses to run an analyzer. The catalog checks version keys referenced by libraries matching the Maven
 * groups or plugin IDs in [groups]. It pins this version if exactly one of those keys has that value.
 *
 * @property name the component's name in the model
 * @property version the version the build uses
 */
data class Versioned(
    val name: String,
    val groups: List<String>,
    val version: String
)

/** Returns the module version Gradle fetched as [file], labeled with [name], or null if [file] is outside Gradle's module cache. */
fun fetched(name: String, file: String): Versioned? =
    FETCHED.find(file)?.let { Versioned(name, listOf(it.groupValues[1]), it.groupValues[2]) }

/** Returns the project directory for a jar under its `build` directory, or null for a dependency coordinate. */
fun builtFrom(artifact: String): String? =
    artifact.takeIf { it.endsWith(".jar") && "/build/" in it }?.substringBefore("/build/")

/**
 * A task that may read a file missing from its synced input list. The build computes the list at configuration time, so
 * only another sync can refresh it.
 *
 * @property project The project that owns the task.
 * @property task The task's name.
 */
class Lister(
    val project: ProjectWiring,
    val task: String
)

/** The tools and dependencies a build resolves for an analyzer. */
interface Tooling {
    /** Returns the tools the build resolved for the analyzer in [project]. */
    fun tools(project: ProjectWiring): List<ResolvedTool> =
        emptyList()

    /** Returns the rule jars and other artifacts the builds specify for the analyzer. */
    fun artifacts(reported: Reported): List<String> =
        emptyList()

    /** Returns the versions the builds use to run the analyzer. The model tracks the subset pinned by a version catalog. */
    fun versions(reported: Reported): List<Versioned> =
        emptyList()

    /**
     * Returns a task that may read [relPath] when no task for this analyzer is known to read it, or null if none
     * qualifies. If the file was missing when the task's inputs were listed, another sync of its build determines
     * whether the task reads it.
     */
    fun listing(wiring: Synced, relPath: String): Lister? =
        null

    /** Empty tooling for an analyzer whose build resolves nothing for it. */
    object None : Tooling
}

private val FETCHED = Regex("/modules-2/files-2\\.1/([^/]+)/[^/]+/([^/]+)/[0-9a-f]+/[^/]+$")
