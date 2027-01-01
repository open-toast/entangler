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

internal class Outrun(
    val file: Path,
    val names: Set<String>
)

internal fun reached(contents: List<String>, files: List<Outrun>, read: (Path) -> String?): List<Path> {
    val words = contents.flatMapTo(mutableSetOf(), ::words)
    val found = mutableListOf<Path>()
    var left = files
    do {
        val (next, rest) = left.partition { it.names.any(words::contains) }
        next.forEach { reachable ->
            found.add(reachable.file)
            read(reachable.file)?.let { words.addAll(words(it)) }
        }
        left = rest
    } while (next.isNotEmpty())
    return found
}

private fun words(text: String): Sequence<String> =
    NAME.findAll(text).map { it.value }

private val NAME = Regex("""[A-Za-z_]\w*""")
