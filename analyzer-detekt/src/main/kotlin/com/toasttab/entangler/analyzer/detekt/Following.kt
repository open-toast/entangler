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

import java.nio.file.Path

internal class Following(
    val files: List<Path>,
    val texts: Map<Path, String>,
)

internal fun following(changed: Map<Path, String>, others: List<Path>, read: (Path) -> String?): Following? {
    val names = mutableSetOf<String>()
    val texts = changed.toMutableMap()
    for (text in changed.values) {
        names += declaredAnywhere(text) ?: return null
    }
    var left = others.filter { it !in changed }.map { file -> file to (read(file) ?: return null) }
    val found = mutableListOf<Path>()
    do {
        val (next, rest) = left.partition { (_, text) -> NAME.findAll(text).any { it.value in names } }
        for ((file, text) in next) {
            names += declaredAnywhere(text) ?: return null
            texts[file] = text
            found.add(file)
        }
        left = rest
    } while (next.isNotEmpty())
    return Following(found, texts)
}

/**
 * Returns null even when an `operator` function's name is clear. A call can omit the name, so searching for it can
 * miss callers. The parser also returns null for names in backticks or after a parenthesized receiver because it
 * can't extract them reliably.
 */
internal fun declaredAnywhere(text: String): Set<String>? {
    val code = text.replace(LITERALS, " ")
    if (OPERATOR.containsMatchIn(code)) {
        return null
    }
    val names = mutableSetOf<String>()
    for (match in DECLARING.findAll(code)) {
        val rest = withoutTypeParameters(code.substring(match.range.last + 1).substringBefore('\n').trimStart())
        val name =
            when (match.value) {
                "fun" -> function(rest)
                "val", "var" -> property(rest)
                else -> type(rest)
            }
        names += name ?: return null
    }
    return names - ""
}

private fun function(rest: String): String? =
    when {
        rest.startsWith("interface") -> ""
        rest.startsWith('(') -> "".takeIf { !received(rest) }
        else -> named(rest.substringBefore('('))
    }

private fun property(rest: String): String? {
    if (rest.startsWith('(')) {
        return "".takeIf { !received(rest) }
    }
    return named(ungeneric(rest).substringBefore(':').substringBefore('=').trim().substringBefore(' '))
}

private fun type(rest: String): String? =
    when {
        rest.isEmpty() || rest.startsWith('`') -> null
        else -> NAME.matchAt(rest, 0)?.value.orEmpty()
    }

private fun named(declarator: String): String? =
    ungeneric(declarator).trim().substringAfterLast('.').takeIf(NAME::matches)

private fun ungeneric(text: String): String =
    generateSequence(text) { held -> GENERIC.replace(held, "").takeIf { it != held } }.last()

private fun received(rest: String): Boolean {
    var depth = 0
    rest.forEachIndexed { index, character ->
        when (character) {
            '(' -> depth++
            ')' -> depth--
        }
        if (depth == 0) {
            return rest.substring(index + 1).trimStart('?', ' ').startsWith('.')
        }
    }
    return true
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

private val NAME = Regex("""[A-Za-z_]\w*""")
private val OPERATOR = Regex("""\boperator\b""")
private val DECLARING = Regex("""(?<![:\w.])(?:fun|val|var|class|interface|object|typealias)\b""")
private val GENERIC = Regex("""<[^<>]*>""")
