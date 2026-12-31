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

import kotlinx.serialization.json.JsonObject

/**
 * A parser for the output of an analyzer's sync reader. An [AnalyzerProvider] lists its module's parsers. The worker
 * parses each section once and stores the result with the synced model.
 */
interface SectionParser {
    /** The ID of the sync reader that produces these sections. */
    val id: String

    /**
     * Decodes a project's section with [reported] into the type returned by
     * [ProjectWiring.section].
     */
    fun project(section: JsonObject, sharing: Sharing): Any

    /** Returns the IDs of entries [section] shares with other projects. The worker drops entries that no stored project references. */
    fun names(section: JsonObject): List<String> =
        emptyList()

    /** Decodes a shared entry into the value returned by [Synced.shared]. */
    fun shared(entry: JsonObject): Any =
        entry
}

/** A project section that can report missing analyzer inputs from an older sync. */
interface Dated {
    /**
     * Returns a phrase naming the input the sync missed for [relPath], or null if it collected everything the analyzer
     * needs. Syncing with this worker collects the missing input.
     */
    fun lacks(relPath: String): String?
}

/** A cache that lets parsers reuse the same object for equal values within one build's model. */
interface Sharing {
    /** Returns the same string instance for equal values of [text]. */
    fun text(text: String): String

    /** Returns the same list instance for equal [texts] and shares its strings as [text] does. */
    fun texts(texts: List<String>): List<String>

    /** Returns the same list for projects that report the same jars. */
    fun jars(paths: List<String>): List<String>

    /** Returns the trees the sync listed in [reported]. */
    fun trees(reported: List<TreeReport>): List<Tree>

    /** Returns the same object for equal [includes] and [excludes] lists. */
    fun patterns(includes: List<String>, excludes: List<String>): Patterns

    /** Applies [finish] to the first [value] and reuses the result for all equal values. */
    fun <T : Any> same(value: T, finish: (T) -> T): T
}
