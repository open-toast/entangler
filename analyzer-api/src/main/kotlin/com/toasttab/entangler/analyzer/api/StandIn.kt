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

import java.nio.file.Path

/** A description of the Gradle tasks that run an analyzer and how fully it reproduces their results. */
interface StandIn {
    /**
     * Sentences shown to the agent after "One exception:" describing what only the Gradle tasks check, or null if the
     * analyzer covers everything.
     */
    val exception: String?
        get() = null

    /**
     * A sentence telling the agent what the analyzer reports beyond what the task names suggest, or null if there's
     * nothing to add.
     */
    val also: String?
        get() = null

    /**
     * Returns true if the analyzer reproduces its Gradle tasks' results in [project]. The worker can cover a task only if every
     * analyzer it runs does.
     */
    fun able(project: ProjectWiring): Boolean =
        true

    /** Returns the inputs the analyzer's Gradle tasks read but the worker's analyzer skips. */
    fun unread(reported: Reported): Unread =
        Unread.NOTHING

    /** Returns the files referenced by entries on [line] of the analyzer's baseline. */
    fun baselined(line: String): List<String> =
        emptyList()

    /** Returns the variants for which [task] in [project] runs the analyzer, or an empty list if the task names none. */
    fun variants(project: ProjectWiring, task: String): List<String> =
        emptyList()

    /**
     * Returns true if the analyzer's tasks in [project] also check its dependencies as part of the same project. The
     * worker checks each file as its own project's task would.
     */
    fun judgesDependencies(project: ProjectWiring): Boolean =
        false

    /**
     * Returns unchanged files under [root] where the analyzer's tasks may report new findings after the files in
     * [deleted] are removed. All paths are relative to [root].
     */
    fun leftBehind(root: Path, deleted: List<String>): List<String> =
        emptyList()

    /** An analyzer that reproduces all the results of its Gradle tasks. */
    object Whole : StandIn
}
