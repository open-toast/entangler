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

package com.toasttab.entangler.incremental

import com.toasttab.entangler.analyzer.api.sha256
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Gradle can reuse a suspect model after the worker restarts. Keep the counts in [directory] and treat any unfinished
 * request as suspect because the new worker can't tell what changed during it.
 */
internal class Suspects(
    private val directory: Path
) {
    private val known = ConcurrentHashMap<Path, Int>()
    private val doubts = ConcurrentHashMap<Path, Map<String, Int>>()

    fun of(build: Path): Int =
        known.computeIfAbsent(build) {
            val kept = runCatching { file(build).readText().trim().toInt() }.getOrDefault(0)
            if (asking(build).exists()) {
                kept(build, kept + 1)
                asking(build, false)
                kept + 1
            } else {
                kept
            }
        }

    fun raise(build: Path) {
        known[build] = (of(build) + 1).also { kept(build, it) }
        doubts[build] = emptyMap()
        try {
            again(build).deleteIfExists()
        } catch (_: IOException) {
        }
    }

    fun doubted(build: Path): Map<String, Int> =
        doubts[build] ?: read(build).also { doubts[build] = it }

    fun doubt(build: Path, projects: Set<String>) {
        val before = doubted(build)
        val now = before + projects.associateWith { (before[it] ?: 0) + 1 }
        doubts[build] = now
        try {
            directory.createDirectories()
            again(build).writeText(now.entries.joinToString("") { (project, times) -> "$times $project\n" })
        } catch (_: IOException) {
        }
    }

    private fun read(build: Path): Map<String, Int> {
        if (!again(build).exists()) {
            return emptyMap()
        }
        val kept =
            runCatching {
                again(build).readLines().filter(String::isNotEmpty).associate { it.substringAfter(' ') to it.substringBefore(' ').toInt() }
            }
        if (kept.isFailure) {
            raise(build)
        }
        return kept.getOrDefault(emptyMap())
    }

    fun asking(build: Path, underWay: Boolean) {
        try {
            if (underWay) {
                directory.createDirectories()
                asking(build).writeText("")
            } else {
                asking(build).deleteIfExists()
            }
        } catch (_: IOException) {
        }
    }

    private fun kept(build: Path, times: Int) {
        try {
            directory.createDirectories()
            file(build).writeText("$times\n")
        } catch (_: IOException) {
        }
    }

    private fun file(build: Path): Path =
        directory.resolve(sha256(build.toString()).take(NAME_LENGTH))

    private fun again(build: Path): Path =
        directory.resolve("${sha256(build.toString()).take(NAME_LENGTH)}.again")

    private fun asking(build: Path): Path =
        directory.resolve("${sha256(build.toString()).take(NAME_LENGTH)}.asking")
}

private const val NAME_LENGTH = 16
