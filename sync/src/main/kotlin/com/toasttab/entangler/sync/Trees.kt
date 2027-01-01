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

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.ConfigurableFileTree
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.file.SourceDirectorySet
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.util.PatternSet
import java.io.File
import java.nio.file.Path
import java.util.concurrent.Callable

/**
 * Returns the files, directories and filter patterns in a task or extension's file collection. Describes each file tree by
 * its root and patterns without walking it. If a predicate or two include lists apply to the same tree, the result marks it
 * as `inexact` and includes the patterns it can read.
 *
 * Marks files determined at configuration time as `listed` when a collection hides its sources or a provider or callable
 * returns multiple files. The build may select different files when the checkout changes.
 */
fun ProjectReader.trees(held: Any?): List<Entry> {
    val found = mutableListOf<Entry>()

    fun add(value: Any?, listed: Boolean = false) {
        when (value) {
            null -> Unit

            is SourceDirectorySet -> {
                val includes = listOf(value.includes, value.filter.includes).filter { it.isNotEmpty() }
                val exact = includes.size < 2 && !tests(value.filter) && !tests(value.field("patterns"))
                value.srcDirs.forEach { found += tree(it, includes.firstOrNull(), value.excludes + value.filter.excludes, exact) }
            }

            is ConfigurableFileTree -> found += tree(value.dir, value.includes, value.excludes, !tests(value.patterns))

            is ConfigurableFileCollection -> value.from.forEach(::add)

            is Provider<*> ->
                try {
                    add(value.orNull, several(value.orNull))
                } catch (_: Exception) {
                }

            is FileCollection ->
                value.readOrNull<Iterable<*>>("sources")?.forEach(::add)
                    ?: value.files.forEach { found += tree(it, listed = true) }

            is File -> found += tree(value, listed = listed)

            is Path -> found += tree(value.toFile(), listed = listed)

            is FileSystemLocation -> found += tree(value.asFile, listed = listed)

            is Iterable<*> -> value.forEach { add(it, listed) }

            is Array<*> -> value.forEach { add(it, listed) }

            is Callable<*> ->
                try {
                    val called = value.call()
                    add(called, several(called))
                } catch (_: Exception) {
                }

            is CharSequence -> found += tree(project.file(value.toString()), listed = listed)
        }
    }

    add(held)
    return found.distinct()
}

private fun several(given: Any?): Boolean =
    given is Iterable<*> || given is Array<*>

private fun tests(patterns: Any?): Boolean =
    (patterns as? PatternSet)?.let { it.includeSpecs.isNotEmpty() || it.excludeSpecs.isNotEmpty() } == true

private fun ProjectReader.tree(
    at: File,
    includes: Collection<String>? = null,
    excludes: Collection<String>? = null,
    exact: Boolean = true,
    listed: Boolean = false,
): Entry {
    val tree = entry("path" to rel(at))
    if (!includes.isNullOrEmpty()) {
        tree["includes"] = includes.toList()
    }
    if (!excludes.isNullOrEmpty()) {
        tree["excludes"] = excludes.toList()
    }
    if (!exact) {
        tree["inexact"] = true
    }
    if (listed) {
        tree["listed"] = true
    }
    return tree
}
