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

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.WholeJars
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile
import kotlin.io.path.name
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

internal fun jarOf(jar: Path, text: String, written: LocalDateTime? = null): Path {
    JarOutputStream(jar.outputStream()).use { out ->
        out.putNextEntry(JarEntry("rules/Rule.class").also { entry -> written?.let(entry::setTimeLocal) })
        out.write(text.toByteArray())
        out.closeEntry()
    }
    return jar
}

private val AT_AN_R = LocalDateTime.of(2026, 3, 4, 9, 2, 36)
private const val LOCAL_HEADER = 30
private const val NAME_LENGTH_AT = 26
private const val EXTRA_LENGTH_AT = 28
private const val BITS = 8

private fun held(jar: Path): List<Pair<Long, List<Byte>>>? =
    try {
        ZipFile(jar.toFile()).use { zip ->
            zip
                .entries()
                .asSequence()
                .map { entry -> entry.size to zip.getInputStream(entry).use { it.readBytes().toList() } }
                .toList()
        }
    } catch (_: IOException) {
        null
    }

class WholeJarsTest {
    private val directory = Files.createTempDirectory("whole")
    private val copies = directory.resolve("copies")
    private val whole = WholeJars(Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic, Instant::now), copies)

    @Test
    fun `copies a jar by content hash and reuses the copy while the jar is unchanged`() {
        val jar = jarOf(directory.resolve("checks.jar"), "first")
        val same = jarOf(directory.resolve("same.jar"), "first")

        val copy = whole.of(jar)

        assertThat(copy!!.parent).isEqualTo(copies)
        assertThat(copy.readBytes()).isEqualTo(jar.readBytes())
        assertThat(whole.of(jar)).isEqualTo(copy)
        assertThat(whole.of(same)).isEqualTo(copy)
    }

    @Test
    fun `rebuilding a jar in place creates a new copy and leaves the old one intact`() {
        val jar = jarOf(directory.resolve("checks.jar"), "first")
        val before = jar.readBytes()
        val first = whole.of(jar)

        jarOf(jar, "second, and longer")
        val second = whole.of(jar)

        assertThat(second).isNotEqualTo(first)
        assertThat(first!!.readBytes()).isEqualTo(before)
        assertThat(second!!.readBytes()).isEqualTo(jar.readBytes())
    }

    @Test
    fun `rejects missing, truncated or corrupt jars without leaving files behind`() {
        val made = jarOf(directory.resolve("made.jar"), "an entry long enough to cut and to overwrite a part of", AT_AN_R).readBytes()
        val short = directory.resolve("short.jar").also { it.writeBytes(made.copyOf(made.size / 2)) }
        val data = LOCAL_HEADER + made[NAME_LENGTH_AT] + made[EXTRA_LENGTH_AT]
        val rewritten = directory.resolve("rewritten.jar").also { it.writeBytes(made.copyOf().also { bytes -> bytes[data]++ }) }

        assertThat(whole.of(directory.resolve("missing.jar"))).isNull()
        assertThat(whole.of(short)).isNull()
        assertThat(whole.of(rewritten)).isNull()
        assertThat(Files.list(copies).use { files -> files.map { it.name }.toList() }).isEmpty()
    }

    @Test
    fun `accepts a single-bit change to a jar only if every entry keeps its length and contents`() {
        val jar = jarOf(directory.resolve("made.jar"), "an entry to change every bit of", AT_AN_R)
        val made = jar.readBytes()
        val before = held(jar)

        val passed =
            made.indices.flatMap { at ->
                (0 until BITS).filter { bit ->
                    val changed = directory.resolve("changed-$at-$bit.jar")
                    changed.writeBytes(made.copyOf().also { bytes -> bytes[at] = (bytes[at].toInt() xor (1 shl bit)).toByte() })
                    whole.of(changed) != null && held(changed) != before
                }.map { bit -> at to bit }
            }

        assertThat(passed).isEmpty()
    }
}
