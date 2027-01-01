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

package com.toasttab.entangler.analyzer.api

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/**
 * Immutable copies of build jars stored under [directory] and named by content. Tools can keep a copy open across builds
 * without seeing partial writes or changes.
 *
 * @param now a monotonic clock for measuring how long it's been since [of] returned a copy
 */
class WholeJars(
    private val files: FileFacts,
    private val directory: Path,
    private val now: () -> Duration
) {
    private val known = ConcurrentHashMap<String, Path>()
    private val returned = ConcurrentHashMap<Path, Duration>()
    private val trimming = ReentrantReadWriteLock()

    /**
     * Returns a snapshot of [jar], or null if the jar is unreadable or incomplete, as can happen during a build. Request the
     * snapshot again before each use because [trim] deletes snapshots this method hasn't returned recently.
     */
    fun of(jar: Path): Path? {
        val stamp = files.stamp(jar)
        known[stamp]?.takeIf { copy -> kept(copy) { copy.exists() } }?.let { return it }
        val bytes =
            try {
                jar.readBytes()
            } catch (_: IOException) {
                return null
            }
        val copy = directory.resolve("${sha256(bytes)}.jar")
        if (!kept(copy) { copy.exists() || write(bytes, copy) }) {
            return null
        }
        if (files.stamp(jar) == stamp) {
            known[stamp] = copy
        }
        return copy
    }

    /** Deletes every file in the directory that [of] hasn't returned within [unused] and returns the deleted files' paths. */
    fun trim(unused: Duration): List<Path> =
        trimming.write {
            val since = now() - unused
            val held = runCatching { directory.listDirectoryEntries() }.getOrDefault(emptyList())
            val deleted =
                held
                    .filter { copy -> returned[copy]?.let { it >= since } != true }
                    .filter { copy -> runCatching { copy.deleteIfExists() }.isSuccess }
            returned.keys.retainAll((held - deleted.toSet()).toSet())
            known.values.retainAll(returned.keys)
            deleted
        }

    private fun kept(copy: Path, there: () -> Boolean): Boolean =
        trimming.read {
            returned[copy] = now()
            there()
        }

    private fun write(bytes: ByteArray, copy: Path): Boolean {
        directory.createDirectories()
        val written = Files.createTempFile(directory, "writing", ".jar")
        try {
            written.writeBytes(bytes)
            if (!whole(written)) {
                return false
            }
            Files.move(written, copy, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } finally {
            written.deleteIfExists()
        }
    }

    private fun whole(jar: Path): Boolean =
        try {
            ZipFile(jar.toFile()).use { zip ->
                zip.entries().asSequence().all { entry -> zip.getInputStream(entry).use { held -> listed(held, entry) } }
            }
        } catch (_: IOException) {
            false
        }

    private fun listed(held: InputStream, entry: ZipEntry): Boolean {
        val sum = CRC32()
        val buffer = ByteArray(BUFFER)
        var left = entry.size
        while (true) {
            val read = held.read(buffer)
            if (read < 0) {
                return left == 0L && sum.value == entry.crc
            }
            if (read > left) {
                return false
            }
            sum.update(buffer, 0, read)
            left -= read
        }
    }
}

private const val BUFFER = 8192
