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

package com.toasttab.entangler.workspace

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

internal class Sightings(
    private val clock: () -> Instant
) {
    private class Sighting(
        val key: Any?,
        val made: FileTime,
        val at: Instant
    )

    private val seen = ConcurrentHashMap<Path, Sighting>()

    fun there(file: Path, moment: Instant): Boolean? {
        val attributes = runCatching { Files.readAttributes(file, BasicFileAttributes::class.java) }.getOrNull()
        if (attributes == null) {
            seen.remove(file)
            return null
        }
        val key = attributes.fileKey()
        val made = attributes.creationTime()
        val sighting = seen.compute(file) { _, last -> last?.takeIf { it.key == key && it.made == made } ?: Sighting(key, made, clock()) }
        return !made.toInstant().plus(STEP).isAfter(moment) || checkNotNull(sighting).at.isBefore(moment)
    }
}

private val STEP = Duration.ofSeconds(2)
