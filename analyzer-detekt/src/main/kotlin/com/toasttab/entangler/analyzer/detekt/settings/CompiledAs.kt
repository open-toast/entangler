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

package com.toasttab.entangler.analyzer.detekt.settings

/**
 * Returns the class paths the Kotlin compiler generates for the top-level declarations in [content] at [relPath]. Paths are
 * relative to the class directory or jar root and omit the extension. The result includes the default or explicit facade
 * name for functions and properties, the file's part class for a multifile facade, and one class for each name in
 * [declared].
 */
fun compiledAs(relPath: String, content: String, declared: Set<String>): List<String> {
    val directory = PACKAGE.find(content)?.groupValues?.get(1)?.replace("`", "")?.replace('.', '/')
    val part = part(relPath.substringAfterLast('/').substringBeforeLast('.'))
    val given = FILE_NAME.find(content)?.groupValues?.get(1)
    val facades =
        when {
            given == null -> listOf(part)
            MULTIFILE.containsMatchIn(content) -> listOf(given, "${given}__$part")
            else -> listOf(given)
        }
    return (facades + declared).map { if (directory == null) it else "$directory/$it" }
}

private fun part(stem: String): String {
    val plain = UNNAMEABLE.replace(stem, "_")
    val start = plain.firstOrNull() ?: return "_Kt"
    return (if (Character.isJavaIdentifierStart(start)) plain.replaceFirstChar(Char::uppercaseChar) else "_$plain") + "Kt"
}

private val PACKAGE = Regex("""^\s*package\s+([\w.`]+)""", RegexOption.MULTILINE)
private val FILE_NAME = Regex("""@file\s*:[^\n]*?JvmName\s*\(\s*(?:name\s*=\s*)?"([^"]+)"""")
private val MULTIFILE = Regex("""@file\s*:[^\n]*?JvmMultifileClass""")
private val UNNAMEABLE = Regex("""[^\p{L}\p{Nd}]""")
