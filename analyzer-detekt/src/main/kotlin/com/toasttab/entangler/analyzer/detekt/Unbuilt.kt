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
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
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

internal fun wholeOf(sources: List<Path>, room: Int): List<Path>? {
    val files =
        sources.flatMap { directory ->
            val held =
                runCatching {
                    Files
                        .find(directory, Int.MAX_VALUE, { file, facts -> facts.isRegularFile && COMPILED.any(file.toString()::endsWith) })
                        .use { found -> found.limit(room + 1L).toList() }
                }
            held.getOrDefault(emptyList())
        }
    return files.sorted().takeIf { it.isNotEmpty() && it.size <= room && it.all { file -> file.toString().endsWith(KOTLIN) } }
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

private fun built(name: String, outputs: List<Path>): Boolean =
    outputs.any { it.resolve("$name.class").exists() || it.resolve("${name}Kt.class").exists() }

private const val JAVA = ".java"
private val COMPILED = listOf(KOTLIN, JAVA)
private val PACKAGE = Regex("""(?m)^package\s+([\w.]+)""")
private val IMPORT = Regex("""(?m)^import\s+([\w.]+)""")
