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

import com.toasttab.entangler.analyzer.api.ResourceClass
import com.toasttab.entangler.analyzer.api.Unbuilt
import java.io.DataInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.readText

internal fun resourcesBehind(root: Path, errors: List<String>, classes: List<ResourceClass>): List<Unbuilt> {
    val names = unresolved(errors)
    if (names.isEmpty()) {
        return emptyList()
    }
    return classes.mapNotNull { generated ->
        val written = written(generated.jar)
        val fields = fields(generated.jar)
        val lacked = names.filter { it !in fields }
        if (written == 0L || lacked.isEmpty()) {
            return@mapNotNull null
        }
        val declaring = later(generated.set.sources, written).map { it to resourceNames(it) }
        lacked.firstNotNullOfOrNull { name ->
            declaring.firstOrNull { (_, declared) -> name in declared }?.let { (file, _) ->
                generated.set.copy(behind = "${root.relativize(file)}, which declares $name")
            }
        }
    }
}

internal fun resourceNames(file: Path): Set<String> {
    val values = file.parent.name.substringBefore('-') == VALUES
    val named = if (values) emptySet() else setOf(field(file.name.substringBefore('.')))
    if (file.extension != XML) {
        return named
    }
    val text = runCatching { file.readText() }.getOrDefault("")
    val ids = ID.findAll(text).mapTo(mutableSetOf()) { field(it.groupValues[1]) }
    if (!values) {
        return named + ids
    }
    val styled =
        STYLEABLE.findAll(text).flatMap { styleable ->
            NAMED.findAll(styleable.groupValues[2]).map { field("${styleable.groupValues[1]}_${it.groupValues[1]}") }
        }
    return ids + NAMED.findAll(text).map { field(it.groupValues[1]) } + styled
}

private fun field(name: String): String =
    name.replace(UNNAMEABLE, "_")

private fun later(directories: List<Path>, since: Long): List<Path> =
    directories.flatMap { directory ->
        val found =
            runCatching {
                Files
                    .find(directory, Int.MAX_VALUE, { _, facts -> facts.isRegularFile && facts.lastModifiedTime().toMillis() > since })
                    .use { it.toList() }
            }
        found.getOrDefault(emptyList()).sorted()
    }

private fun fields(jar: Path): Set<String> =
    runCatching {
        ZipFile(jar.toFile()).use { zip ->
            zip
                .entries()
                .asSequence()
                .filter { it.name.substringAfterLast('/').startsWith(RESOURCE_CLASS) && it.name.endsWith(CLASS) }
                .flatMapTo(mutableSetOf()) { entry -> zip.getInputStream(entry).use { constants(DataInputStream(it)) } }
        }
    }
        .getOrDefault(emptySet())

private fun constants(input: DataInputStream): List<String> {
    input.skipBytes(HEADER)
    val count = input.readUnsignedShort()
    val texts = mutableListOf<String>()
    var index = 1
    while (index < count) {
        val tag = input.readUnsignedByte()
        when (tag) {
            TEXT -> texts += input.readUTF()
            in WIDE -> input.skipBytes(WIDE_LENGTH)
            in SHORT -> input.skipBytes(SHORT_LENGTH)
            HANDLE -> input.skipBytes(HANDLE_LENGTH)
            else -> input.skipBytes(PAIR_LENGTH)
        }
        index += if (tag in WIDE) 2 else 1
    }
    return texts
}

private fun written(file: Path): Long =
    runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(0)

private const val VALUES = "values"
private const val XML = "xml"
private const val RESOURCE_CLASS = "R$"
private const val CLASS = ".class"
private val ID = Regex("""@\+id/([\w.]+)""")
private val NAMED = Regex("""<[\w-]+\s[^>]*?\bname\s*=\s*"([^"]+)"""")
private val STYLEABLE = Regex("""<declare-styleable\s[^>]*?\bname\s*=\s*"([^"]+)"[^>]*>([\s\S]*?)</declare-styleable>""")
private val UNNAMEABLE = Regex("""[^\w]""")

private const val HEADER = 8
private const val TEXT = 1
private const val HANDLE = 15

private val WIDE = setOf(5, 6)

private val SHORT = setOf(7, 8, 16, 19, 20)
private const val WIDE_LENGTH = 8
private const val SHORT_LENGTH = 2
private const val HANDLE_LENGTH = 3
private const val PAIR_LENGTH = 4
