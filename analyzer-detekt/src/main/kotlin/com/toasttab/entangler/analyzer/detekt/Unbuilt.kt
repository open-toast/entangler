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

import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.Unbuilt
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries

internal fun unbuilt(own: Path, content: String, sources: List<Path>, outputs: List<Path>): List<Path> {
    val imported = IMPORT.findAll(content).map { it.groupValues[1].split('.') }.toList()
    val named =
        sources.flatMap { directory ->
            imported.flatMap { names -> (names.size downTo 2).map { directory.resolve(names.take(it).joinToString("/") + KOTLIN) } }
        }
    val beside = own.parent?.let { runCatching { it.listDirectoryEntries("*$KOTLIN") }.getOrNull() }.orEmpty().sorted()
    return (named + beside).distinct().filter { file ->
        val directory = sources.firstOrNull { file.startsWith(it) }
        file != own && directory != null && file.isRegularFile() && !built(directory.relativize(file).toString().removeSuffix(KOTLIN), outputs)
    }
}

internal fun filed(content: String, sources: List<Path>, names: Set<String>): Boolean {
    val own = PACKAGE.find(content)?.groupValues?.get(1)?.split('.').orEmpty()
    val beside = names.map { own + it }
    val imported =
        IMPORT.findAll(content).map { it.groupValues[1].split('.') }.flatMap { segments ->
            (segments.size downTo 1).map { segments.take(it) }.filter { path -> path.any(names::contains) }
        }
    return (beside + imported).any { path ->
        sources.any { directory -> COMPILED.any { directory.resolve(path.joinToString("/") + it).isRegularFile() } }
    }
}

internal fun generated(set: Unbuilt, own: Path, content: String, visible: List<Path>, names: Set<String>): Boolean =
    set.generated && set.sources.any(own::startsWith) && names.any { !filed(content, visible, setOf(it)) }

internal fun ownName(content: String, visible: List<Path>, name: String, line: Int, column: Int): Boolean {
    val text = content.lineSequence().elementAtOrNull(line - 1).orEmpty()
    val imports = IMPORT.findAll(content).map { it.groupValues[1].split('.') }.filter { it.last() == name }.toList()
    val importing = text.trimStart().startsWith("import ")
    if (!importing && text.getOrNull(column - 2) == '.') {
        return false
    }
    val named = if (importing) imports.filter { text.contains(it.joinToString(".")) } else imports
    return (named.isEmpty() && !importing) ||
        named.any { path -> visible.any { it.resolve(path.dropLast(1).joinToString("/")).isDirectory() } }
}

internal fun ungenerated(name: String, set: Unbuilt): String =
    "No source file here declares $name. The build generates sources for ${set.named}: if $name is one it generates, " +
        (set.builder?.let { "$it makes it" } ?: "compiling them with Gradle makes it") +
        ", and the file is checked again here once that has run."

private fun built(name: String, outputs: List<Path>): Boolean =
    outputs.any { it.resolve("$name.class").exists() || it.resolve("${name}Kt.class").exists() }

private const val JAVA = ".java"
private val COMPILED = listOf(KOTLIN, JAVA)
private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
private val IMPORT = Regex("""(?m)^import\s+([\w.]+)""")
