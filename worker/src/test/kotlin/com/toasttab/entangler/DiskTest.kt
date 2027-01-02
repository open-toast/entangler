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
import com.toasttab.entangler.analyzer.api.sha256
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

class DiskTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("disk").createDirectories()
    private val disk = Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic, Instant::now)
    private val later = Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic) { Instant.now() + Duration.ofMinutes(1) }

    @Test
    fun `returns the missing file stamp for an absent file`() {
        val missing = directory.resolve("missing.jar")

        assertThat(disk.exists(missing)).isFalse()
        assertThat(disk.stamp(missing)).isEqualTo(disk.stamp(listOf(null)))
        assertThat(disk.text(missing)).isNull()
    }

    @Test
    fun `an overlong filename gets the same stamp as a missing file`() {
        val unreadable = directory.resolve("n".repeat(2000))

        assertThat(disk.stamp(unreadable)).isEqualTo(disk.stamp(listOf(null)))
        assertThat(disk.exists(unreadable)).isFalse()
    }

    @Test
    fun `reads source verbatim and returns no source for directories or missing files`() {
        val source = directory.resolve("A.kt").also { it.writeText("class A\n") }

        assertThat(disk.source(source)).isEqualTo("class A\n")
        assertThat(disk.source(directory)).isNull()
        assertThat(disk.source(directory.resolve("B.kt"))).isNull()
    }

    @Test
    fun `rereads a rewritten file and updates its stamp`() {
        val file = directory.resolve("rules.yml").also { it.writeText("one") }
        val before = disk.stamp(file)
        val name = disk.identity(listOf(file))
        assertThat(disk.text(file)).isEqualTo("one")

        file.writeText("three")

        assertThat(disk.stamp(file)).isNotEqualTo(before)
        assertThat(disk.identity(listOf(file))).isNotEqualTo(name)
        assertThat(disk.text(file)).isEqualTo("three")
    }

    @Test
    fun `evicts cached file contents after the idle timeout`() {
        var now = Duration.ZERO
        val brief = Disk(SPANS, Duration.ZERO, Duration.ofMillis(50), { now }, Instant::now)
        val file = directory.resolve("rules.yml").also { it.writeText("one") }
        val written = Files.getLastModifiedTime(file)
        assertThat(brief.text(file)).isEqualTo("one")
        file.writeText("two")
        Files.setLastModifiedTime(file, written)
        assertThat(brief.text(file)).isEqualTo("one")

        now += Duration.ofMillis(150)

        assertThat(brief.text(file)).isEqualTo("two")
    }

    @Test
    fun `identical files at different paths share an identity but have distinct stamps`() {
        val here = directory.resolve("here").createDirectories().resolve("rules.jar").also { it.writeText("rules") }
        val there = directory.resolve("there").createDirectories().resolve("rules.jar").also { it.writeText("rules") }

        assertThat(disk.identity(listOf(here))).isEqualTo(disk.identity(listOf(there)))
        assertThat(disk.stamp(here)).isNotEqualTo(disk.stamp(there))
    }

    @Test
    fun `refreshes the directory listing and stamp when a jar is added or removed`() {
        val tool = directory.resolve("tool").createDirectories()
        val first = tool.resolve("b.jar").also { it.writeText("b") }
        tool.resolve("notes.txt").writeText("not a jar")
        val one = disk.stamp(tool)
        assertThat(disk.jars(tool)).containsExactly(first)

        val second = tool.resolve("a.jar").also { it.writeText("a") }
        val two = disk.stamp(tool)

        assertThat(disk.jars(tool)).containsExactly(second, first).inOrder()
        assertThat(two).isNotEqualTo(one)

        first.deleteExisting()

        assertThat(disk.jars(tool)).containsExactly(second)
        assertThat(disk.stamp(tool)).isNotEqualTo(two)
    }

    @Test
    fun `adding an entry changes the directory stamp even if its modification time stays the same`() {
        val tool = directory.resolve("tool").createDirectories()
        tool.resolve("a.jar").writeText("a")
        val modified = Files.getLastModifiedTime(tool)
        val one = disk.stamp(tool)

        val added = tool.resolve("b.jar").also { it.writeText("b") }
        Files.setLastModifiedTime(tool, modified)

        assertThat(Files.getLastModifiedTime(tool)).isEqualTo(modified)
        assertThat(disk.stamp(tool)).isNotEqualTo(one)
        assertThat(disk.jars(tool)).contains(added)
    }

    @Test
    fun `returns no jars for a missing directory`() {
        assertThat(disk.jars(directory.resolve("missing"))).isEmpty()
    }

    @Test
    fun `a missing file is stable immediately and becomes unsettled when created`() {
        val script = directory.resolve("build.gradle")

        val absent = disk.settled(script)
        script.writeText("// a build script\n")

        assertThat(absent).isNotNull()
        assertThat(absent).isEqualTo(disk.held(directory.resolve("build.gradle.kts")))
        assertThat(disk.held(script)).isNotEqualTo(absent)
        assertThat(disk.settled(script)).isNull()
        assertThat(later.settled(script)).isEqualTo(disk.held(script))
    }

    @Test
    fun `reuses the hash of an unchanged source file first read well after its last edit`() {
        val source = directory.resolve("A.kt").also { it.writeText("class A\n") }

        val (names, reads) = reading { List(3) { later.sourceName(source) } }

        assertThat(names.toSet()).containsExactly(sha256("class A\n"))
        assertThat(reads).isEqualTo(1)
        assertThat(later.sourceName(directory)).isNull()
        assertThat(later.sourceName(directory.resolve("B.kt"))).isNull()
    }

    @Test
    fun `rereads a recently edited source file until a read falls outside the edit window`() {
        var ahead = Duration.ZERO
        val moving = Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic) { Instant.now() + ahead }
        val source = directory.resolve("A.kt").also { it.writeText("class A\n") }

        val (_, soon) = reading { List(2) { moving.sourceName(source) } }
        ahead = Duration.ofMinutes(1)
        val (names, settled) = reading { List(2) { moving.sourceName(source) } }

        assertThat(soon).isEqualTo(2)
        assertThat(settled).isEqualTo(1)
        assertThat(names.toSet()).containsExactly(sha256("class A\n"))
    }

    @Test
    fun `rereads a same-size rewrite even if the modification time is restored`() {
        val source = directory.resolve("A.kt").also { it.writeText("class A\n") }
        val modified = Files.getLastModifiedTime(source)
        val before = later.sourceName(source)
        val probe = directory.resolve("probe")
        do {
            probe.writeText("")
        } while (changed(probe) <= changed(source))

        source.writeText("class B\n")
        Files.setLastModifiedTime(source, modified)

        assertThat(Files.getLastModifiedTime(source)).isEqualTo(modified)
        assertThat(before).isEqualTo(sha256("class A\n"))
        assertThat(later.sourceName(source)).isEqualTo(sha256("class B\n"))
    }

    @Test
    fun `rereads a replacement file even if its size and modification time match`() {
        val source = directory.resolve("A.kt").also { it.writeText("class A\n") }
        val before = later.sourceName(source)
        val other = directory.resolve("B.kt").also { it.writeText("class B\n") }
        Files.setLastModifiedTime(other, Files.getLastModifiedTime(source))

        Files.move(other, source, StandardCopyOption.REPLACE_EXISTING)

        assertThat(before).isEqualTo(sha256("class A\n"))
        assertThat(later.sourceName(source)).isEqualTo(sha256("class B\n"))
    }
}

private fun <T> reading(block: () -> T): Pair<T, Int> =
    SPANS.open().use { span -> span.during(block) to span.counted(SOURCES) }

private fun changed(file: Path): FileTime =
    Files.getAttribute(file, "unix:ctime") as FileTime
