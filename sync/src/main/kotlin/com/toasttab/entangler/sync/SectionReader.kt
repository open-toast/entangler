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

package com.toasttab.entangler.sync

/**
 * A reader for one analyzer's configuration in a Gradle project. Register the implementation in `META-INF/services` in a
 * jar on the sync classpath. It runs inside the build being synced and can use only the Gradle API and this package.
 */
interface SectionReader {
    /** The section's key in the project model. */
    val id: String

    /**
     * The prefixes of task type names registered by the analyzer plugin. Sync skips creating these tasks to inspect their
     * dependencies because they perform build work.
     */
    val owns: List<String>
        get() = emptyList()

    /**
     * Returns the analyzer configuration for [reader]'s project, or null if the project doesn't configure the analyzer.
     * Records each task that runs only this analyzer in [ProjectReader.analysis].
     */
    fun read(reader: ProjectReader): Section?
}

/** One analyzer's section of the project model. */
interface Section {
    /** JSON data shared across projects in the build, keyed by the IDs referenced in this section's entry. */
    val shared: Map<String, String>
        get() = emptyMap()

    /** Returns this section's entry in the project model after [graph] identifies which tasks lead to analyzers. */
    fun entry(graph: TaskGraph): Entry
}

/** Returns a section that always reports [entry], regardless of task dependencies. */
fun section(entry: Entry): Section =
    object : Section {
        override fun entry(graph: TaskGraph): Entry =
            entry
    }
