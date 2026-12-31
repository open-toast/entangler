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
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/**
 * Immutable copies of build jars stored under [directory] and named by content. Tools can keep a copy open without reading a
 * partially written jar or seeing its contents change on the next build.
 */
class WholeJars(
    private val files: FileFacts,
    private val directory: Path
) {
    private val known = ConcurrentHashMap<String, Path>()

    /** Returns a snapshot of [jar], or null if the jar is unreadable or incomplete, as it may be during a build. */
    fun of(jar: Path): Path? {
        val stamp = files.stamp(jar)
        known[stamp]?.takeIf { it.exists() }?.let { return it }
        val bytes =
            try {
                jar.readBytes()
            } catch (_: IOException) {
                return null
            }
        val copy = directory.resolve("${sha256(bytes)}.jar")
        if (!copy.exists() && !write(bytes, copy)) {
            return null
        }
        if (files.stamp(jar) == stamp) {
            known[stamp] = copy
        }
        return copy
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
