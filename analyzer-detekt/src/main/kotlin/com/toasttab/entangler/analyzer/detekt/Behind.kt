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

import com.toasttab.entangler.analyzer.api.Built
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.topLevelNames
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

internal class Declared(
    val top: Set<String>,
    val all: Set<String>
)

internal fun declared(text: String): Declared {
    val top = mutableSetOf<String>()
    val all = mutableSetOf<String>()
    val bodies = ArrayDeque<Boolean>()
    val headers = ArrayDeque<Boolean>()
    var type = false
    var parentheses = 0
    for (line in text.replace(LITERALS) { match -> match.value.filter { it == '\n' } }.lineSequence()) {
        val code = line.trim()
        val leading = if (parentheses == 0) LEADING.find(code)?.groupValues?.get(1) else null
        if (leading != null) {
            type = leading in TYPES && !ANONYMOUS.containsMatchIn(code)
        }
        if (bodies.all { it }) {
            val named = if (leading == null) emptySet() else topLevelNames(code) + DELEGATED.findAll(code).map { it.groupValues[1] }
            val properties = if (type) PROPERTY.findAll(code.substringBefore('{')).map { it.groupValues[1] }.toList() else emptyList()
            all += named + properties
            if (bodies.isEmpty()) {
                top += named
            }
        }
        for (character in code) {
            when (character) {
                '(' -> parentheses++

                ')' -> parentheses--

                '{' -> {
                    bodies.addLast(type && parentheses == 0)
                    headers.addLast(type && parentheses > 0)
                    type = false
                }

                '}' -> {
                    bodies.removeLastOrNull()
                    type = headers.removeLastOrNull() == true
                }
            }
        }
    }
    return Declared(top, all)
}

internal fun declaring(own: Path, content: String, roots: List<Path>, declared: (Path) -> Set<String>): List<Path> {
    val wanted = wanted(content)
    return roots.distinct().flatMap { wanted.under(it, own, declared) }.distinct()
}

internal fun wanted(content: String): Wanted {
    val words = WORD.findAll(content).mapTo(mutableSetOf()) { it.value }
    val wanted = Wanted()
    FILE_PACKAGE.find(content)?.groupValues?.get(1).orEmpty().let { wanted.at(it.split('.').filter(String::isNotEmpty)).names += words }
    IMPORTED_PATH.findAll(content).forEach { match ->
        val path = match.groupValues[1].split('.')
        if (match.groupValues[2].isEmpty()) {
            path.drop(1).forEachIndexed { index, name -> wanted.at(path.take(index + 1)).names += name }
        } else {
            wanted.at(path).names += words
        }
    }
    return wanted
}

internal class Wanted {
    val names = mutableSetOf<String>()
    private val packages = mutableMapOf<String, Wanted>()

    fun declares(root: Path, file: Path, declared: (Path) -> Set<String>): Boolean {
        val within = root.relativize(file.parent).map { it.toString() }.filter(String::isNotEmpty)
        val wanted = within.fold(this as Wanted?) { found, name -> found?.packages?.get(name) }
        return wanted != null && declared(file).any(wanted.names::contains)
    }

    fun at(path: List<String>): Wanted =
        path.fold(this) { wanted, name -> wanted.packages.getOrPut(name, ::Wanted) }

    fun under(directory: Path, own: Path, declared: (Path) -> Set<String>): List<Path> {
        val listed = if (names.isNotEmpty() || packages.size > ASKED) entries(directory) else null
        val files = if (names.isEmpty()) emptyList() else listed.orEmpty().filter { it.toString().endsWith(KOTLIN) && it != own }.sorted()
        val there = listed?.mapTo(mutableSetOf()) { it.fileName.toString() }
        return files.filter { file -> declared(file).any(names::contains) } +
            packages
                .filter { (name, _) -> there?.contains(name) ?: directory.resolve(name).isDirectory() }
                .flatMap { (name, wanted) -> wanted.under(directory.resolve(name), own, declared) }
    }

    private fun entries(directory: Path): List<Path> =
        runCatching { directory.listDirectoryEntries() }.getOrDefault(emptyList())
}

internal fun behind(
    root: Path,
    content: String,
    errors: List<String>,
    built: List<Built>,
    files: List<Path>,
    read: (Path) -> String?
): List<Behind> {
    val names = unresolved(errors)
    if (names.isEmpty() || built.isEmpty()) {
        return emptyList()
    }
    val imports = IMPORTED.findAll(content).map { it.groupValues[1] to it.groupValues[2] }.toList()
    val texts =
        files.distinct().mapNotNull { file ->
            val made = built.firstOrNull { set -> set.set.sources.any(file::startsWith) }
            val text = if (made == null) null else read(file)?.takeIf { names.any(it::contains) }
            if (made == null || text == null) null else Read(file, made, text, declared(text))
        }
    return names
        .flatMap { name ->
            texts
                .filter { name in it.declared.all && (it.imported(name, imports) || newer(root, it.file, it.made)) }
                .map { Behind(it.made.set.copy(behind = "${root.relativize(it.file)}, which declares $name"), it.file, name) }
        }
        .distinctBy { it.set.named }
}

internal class Behind(
    val set: Unbuilt,
    val file: Path,
    val name: String
)

internal fun unknownPackage(content: String, text: String, name: String, errors: List<Pair<Int, String>>): String? {
    val declared = FILE_PACKAGE.find(text)?.groupValues?.get(1).orEmpty()
    val lines = content.lines()
    val unknown =
        errors.any { (line, message) ->
            val imported = IMPORTED.find(lines.getOrNull(line - 1).orEmpty())
            imported?.groupValues?.drop(1) == listOf(declared, name) && unresolved(listOf(message)).any(declared.split('.')::contains)
        }
    return declared.takeIf { unknown }
}

internal fun unresolved(errors: List<String>): List<String> =
    errors.mapNotNull { (UNRESOLVED.find(it) ?: INACCESSIBLE.find(it))?.groupValues?.get(1) }.distinct()

internal fun declarers(errors: List<String>, files: List<Path>, read: (Path) -> String?): List<Path> {
    val names = unresolved(errors)
    if (names.isEmpty()) {
        return emptyList()
    }
    return files.distinct().filter { file ->
        val text = read(file)?.takeIf { names.any(it::contains) }
        text != null && names.any(declared(text).all::contains)
    }
}

private class Read(
    val file: Path,
    val made: Built,
    val text: String,
    val declared: Declared
) {
    fun imported(name: String, imports: List<Pair<String, String>>): Boolean {
        val within = FILE_PACKAGE.find(text)?.groupValues?.get(1).orEmpty()
        val directory = made.set.sources.first(file::startsWith).relativize(file.parent).joinToString(".")
        return name in declared.top && within == directory && imports.contains(within to name)
    }
}

private fun newer(root: Path, file: Path, made: Built): Boolean {
    val lent = made.root.resolve(root.relativize(file))
    return written(file) > made.compiled &&
        (written(lent) > made.compiled || runCatching { Files.mismatch(file, lent) != -1L }.getOrDefault(true))
}

private fun written(file: Path): Long =
    runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0)

private const val ASKED = 2
private val WORD = Regex("""[A-Za-z_]\w*""")
private val IMPORTED_PATH = Regex("""(?m)^import\s+([\w.]+?)(\.\*)?(?:\s+as\s+\w+)?\s*$""")
private val TYPES = setOf("class", "interface", "object")
internal val LITERALS = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])+'|/\\*[\\s\\S]*?\\*/|//[^\\n]*")
private val LEADING =
    Regex(
        """^(?:@[\w.]+(?:\([^)\n]*\))?\s+|[a-z]+[ \t]+)*?(class|interface|object|typealias|fun|val|var|init|constructor|get|set)\b(?!\s+interface\b)"""
    )
private val ANONYMOUS = Regex("""^object\s*[:{]""")
private val DELEGATED = Regex("""^[^={]*\b(?:val|var)\s+(\w+)\s+by\b""")
private val PROPERTY = Regex("""\b(?:val|var)\s+(\w+)""")
private val IMPORTED = Regex("""(?m)^import\s+(?:([\w.]+)\.)?(\w+)(?:\s+as\s+\w+)?\s*$""")
private val INACCESSIBLE =
    Regex("""Cannot access (?:class )?'(?:\w+\.)*(\w+)'(?: which is a supertype of '[^']*')?\. Check your module classpath""")
private val FILE_PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
