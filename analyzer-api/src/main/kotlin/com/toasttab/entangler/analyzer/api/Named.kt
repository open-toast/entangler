package com.toasttab.entangler.analyzer.api

import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

fun named(own: Path, content: String, sources: List<Path>, declared: (Path) -> Set<String>): List<Path> {
    val listed = mutableMapOf<Path, List<Path>>()

    fun within(directory: Path, names: Set<String>): List<Path> =
        listed.getOrPut(directory) {
            if (directory.isDirectory()) {
                runCatching { directory.listDirectoryEntries("*$KOTLIN") }.getOrDefault(emptyList()).sorted()
            } else {
                emptyList()
            }
        }.filter { file -> file != own && declared(file).any(names::contains) }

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

const val MAX_NAMED_SOURCES = 24

private val WORD = Regex("""[A-Za-z_]\w*""")
private val IMPORT = Regex("""(?m)^import\s+([\w.]+?)(\.\*)?(?:\s+as\s+\w+)?\s*$""")
private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
private val TYPES = setOf("class", "interface", "object", "typealias")
private val DECLARATION =
    Regex("""(?m)^(?:@[\w.]+(?:\([^)\n]*\))?\s+|[a-z]+[ \t]+)*?(class|interface|object|typealias|fun|val|var)\s+(?!interface\b)(.*)$""")
