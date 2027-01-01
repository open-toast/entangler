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

package com.toasttab.entangler.analyzer.detekt.tool

import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import org.jetbrains.kotlin.load.kotlin.PackagePartClassUtils
import java.util.Collections
import java.util.WeakHashMap

internal class Facades {
    private val known = Collections.synchronizedMap(WeakHashMap<DetektSource, String>())

    fun of(sources: List<DetektSource>): Set<String> =
        sources.mapNotNullTo(HashSet()) { source -> known.getOrPut(source) { facade(source) }.takeIf { it.isNotEmpty() } }
}

private fun facade(source: DetektSource): String {
    if (MULTIFILE.containsMatchIn(source.content)) {
        return ""
    }
    val named = FILE_NAME.find(source.content)?.groupValues?.get(1)
    val name = named ?: PackagePartClassUtils.getFilePartShortName(source.relPath.substringAfterLast('/'))
    val directory = PACKAGE.find(source.content)?.groupValues?.get(1)?.replace("`", "")?.replace('.', '/')
    return if (directory == null) name else "$directory/$name"
}

private val PACKAGE = Regex("""^\s*package\s+([\w.`]+)""", RegexOption.MULTILINE)
private val FILE_NAME = Regex("""@file\s*:[^\n]*?JvmName\s*\(\s*(?:name\s*=\s*)?"([^"]+)"""")
private val MULTIFILE = Regex("""@file\s*:[^\n]*?JvmMultifileClass""")
