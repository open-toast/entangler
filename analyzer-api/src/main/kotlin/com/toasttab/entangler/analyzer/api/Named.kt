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
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/**
 * Returns Kotlin files in [sources] other than [own] that declare a top-level name used in [content]. The result starts
 * with files that declare explicitly imported names in the corresponding package directories, in import order. Next come
 * files in the current package and wildcard-imported packages that declare a name matching a word in [content].
 *
 * The search misses declarations whose directories don't match their packages. It also misses member references that use no
 * top-level name declared in the member's file.
 *
 * @param own the file containing [content]
 * @param sources the module's source directories available to [own]
 * @param listed lists Kotlin files directly in a directory, as [kotlinIn] does
 * @param declared returns the top-level names [topLevelNames] finds in a file's text
 */
fun named(
    own: Path,
    content: String,
    sources: List<Path>,
    listed: (Path) -> List<Path> = ::kotlinIn,
    declared: (Path) -> Set<String>,
): List<Path> {
    val known = mutableMapOf<Path, List<Path>>()

    fun within(directory: Path, names: Set<String>): List<Path> =
        known
            .getOrPut(directory) { listed(directory) }
            .filter { file -> file != own && declared(file).any(names::contains) }

    val words = WORD.findAll(content).mapTo(mutableSetOf()) { it.value }
    val imports = IMPORT.findAll(content).map { it.groupValues[1].split('.') to it.groupValues[2].isNotEmpty() }.toList()
    val imported =
        imports.filter { (_, whole) -> !whole }.flatMap { (names, _) ->
            sources.flatMap { directory ->
                (names.size - 1 downTo 1).flatMap { within(directory.resolve(names.take(it).joinToString("/")), setOf(names[it])) }
            }
        }
    val whole = imports.filter { (_, whole) -> whole }.map { it.first }
    val packages = listOfNotNull(PACKAGE.find(content)?.groupValues?.get(1)?.split('.')) + whole
    val shared = listOfNotNull(own.parent) + sources.flatMap { directory -> packages.map { directory.resolve(it.joinToString("/")) } }
    return (imported + shared.distinct().flatMap { within(it, words) }).distinct()
}

/** Returns the sorted list of Kotlin files directly in [directory], or an empty list if it isn't a directory or can't be listed. */
fun kotlinIn(directory: Path): List<Path> =
    if (directory.isDirectory()) {
        runCatching { directory.listDirectoryEntries("*$KOTLIN") }.getOrDefault(emptyList()).sorted()
    } else {
        emptyList()
    }

/**
 * Returns the names of top-level Kotlin classes, objects, type aliases, functions and properties declared at the start of
 * a line in [text]. For extensions, returns the name after the receiver.
 */
fun topLevelNames(text: String): Set<String> =
    DECLARATION.findAll(text).mapNotNullTo(mutableSetOf()) { match ->
        val rest = match.groupValues[2]
        if (match.groupValues[1] in TYPES) {
            WORD.matchAt(rest, 0)?.value
        } else {
            val declarator = withoutTypeParameters(rest).substringBefore('(').substringBefore(':').substringBefore('=').trim()
            declarator.substringAfterLast('.').trim('`', ' ').takeIf(WORD::matches)
        }
    }

private fun withoutTypeParameters(declaration: String): String {
    if (!declaration.startsWith('<')) {
        return declaration
    }
    var depth = 0
    declaration.forEachIndexed { index, character ->
        when (character) {
            '<' -> depth++
            '>' -> depth--
        }
        if (depth == 0) {
            return declaration.substring(index + 1).trimStart()
        }
    }
    return ""
}

/** The maximum number of additional Kotlin files an analyzer reads as source alongside the file under analysis. */
const val MAX_SOURCES_BESIDE = 96

private val WORD = Regex("""[A-Za-z_]\w*""")
private val IMPORT = Regex("""(?m)^import\s+([\w.]+?)(\.\*)?(?:\s+as\s+\w+)?\s*$""")
private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
private val TYPES = setOf("class", "interface", "object", "typealias")
private val DECLARATION =
    Regex("""(?m)^(?:@[\w.]+(?:\([^)\n]*\))?\s+|[a-z]+[ \t]+)*?(class|interface|object|typealias|fun|val|var)\s+(?!interface\b)(.*)$""")
