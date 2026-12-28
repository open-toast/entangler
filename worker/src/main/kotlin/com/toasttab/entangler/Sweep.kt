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

package com.toasttab.entangler

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

@OptIn(ExperimentalPathApi::class)
internal fun sweep(scratch: Path, owned: Set<String>, age: Duration, clock: InstantSource): List<Path> {
    val before = clock.instant() - age
    val stale =
        runCatching { scratch.listDirectoryEntries() }
            .getOrDefault(emptyList())
            .filter { it.name !in owned && newest(it)?.isBefore(before) == true }
    return stale.filter { entry -> runCatching { entry.deleteRecursively() }.isSuccess }
}

private fun newest(entry: Path): Instant? =
    runCatching { Files.walk(entry).use { walked -> walked.map { Files.getLastModifiedTime(it).toInstant() }.toList() }.maxOrNull() }.getOrNull()
