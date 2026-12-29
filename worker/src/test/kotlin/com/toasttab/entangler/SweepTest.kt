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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.writeText

private val NOW = Instant.parse("2026-12-27T12:00:00Z")
private val DAY = Duration.ofDays(1)
private val FORTNIGHT = Duration.ofDays(14)
private val OWNED = setOf("shadow", "baseline", "empty")

class SweepTest {
    @TempDir
    lateinit var scratch: Path

    private fun written(relPath: String, ago: Duration): Path {
        val file = scratch.resolve(relPath)
        file.parent.createDirectories()
        file.writeText("")
        generateSequence(file) { it.parent }.takeWhile { it != scratch }.forEach { Files.setLastModifiedTime(it, FileTime.from(NOW - ago)) }
        return file
    }

    @Test
    fun `deletes files untouched for a day unless the worker keeps them or writes are ongoing`() {
        val recording = written("load.jfr", DAY + Duration.ofMinutes(1))
        val recent = written("today.jfr", DAY - Duration.ofMinutes(1))
        val ended = written("sync/0a1b/%app.json", Duration.ofDays(3))
        val tree = written("shadow/1-ab/app/lint-project.xml", Duration.ofDays(3))
        val slice = written("baseline/ab/slice.xml", Duration.ofDays(3))
        val empty = scratch.resolve("empty").createDirectories()
        Files.setLastModifiedTime(empty, FileTime.from(NOW - Duration.ofDays(3)))

        val deleted = sweep(scratch, OWNED, DAY) { NOW }

        assertThat(deleted.map { it.name }).containsExactly("load.jfr", "sync")
        assertThat(listOf(recording, ended).map { it.exists() }).containsExactly(false, false)
        assertThat(listOf(recent, tree, slice, empty).map { it.exists() }).containsExactly(true, true, true, true)
    }

    @Test
    fun `keeps earlier sync output while a sync writes to the same directory`() {
        val earlier = written("sync/0a1b/%app.json", Duration.ofDays(3))
        val running = written("sync/2c3d.log", Duration.ofMinutes(5))
        Files.setLastModifiedTime(scratch.resolve("sync"), FileTime.from(NOW - Duration.ofDays(3)))

        val deleted = sweep(scratch, OWNED, DAY) { NOW }

        assertThat(deleted).isEmpty()
        assertThat(listOf(earlier, running).map { it.exists() }).containsExactly(true, true)
    }

    @Test
    fun `deletes even recent models when the repository checkout is gone`() {
        val gone = written("gone-0a1b/root/1.json", Duration.ofMinutes(5))
        scratch.resolve("gone-0a1b/$CHECKOUT").writeText(scratch.resolve("absent").toString())
        val there = written("there-2c3d/root/1.json", Duration.ofMinutes(5))
        scratch.resolve("there-2c3d/$CHECKOUT").writeText("$scratch\n")

        val deleted = sweepModels(scratch, FORTNIGHT) { NOW }

        assertThat(deleted.map { it.name }).containsExactly("gone-0a1b")
        assertThat(listOf(gone, there).map { it.exists() }).containsExactly(false, true).inOrder()
    }

    @Test
    fun `deletes models past the retention period but keeps those a worker recently marked in use`() {
        val unused = written("unused-0a1b/root/1.json", FORTNIGHT + Duration.ofMinutes(1))
        val unnamed = written("unnamed-2c3d/buildSrc/1.json", FORTNIGHT - Duration.ofMinutes(1))
        val used = written("used-4e5f/root/1.json", Duration.ofDays(60))
        scratch.resolve("used-4e5f/$CHECKOUT").writeText(scratch.toString())
        Files.setLastModifiedTime(scratch.resolve("used-4e5f/$CHECKOUT"), FileTime.from(NOW - Duration.ofDays(2)))
        val blank = written("blank-6a7b/root/1.json", Duration.ofDays(1))
        scratch.resolve("blank-6a7b/$CHECKOUT").writeText("")
        Files.setLastModifiedTime(scratch.resolve("blank-6a7b/$CHECKOUT"), FileTime.from(NOW - Duration.ofDays(1)))

        val deleted = sweepModels(scratch, FORTNIGHT) { NOW }

        assertThat(deleted.map { it.name }).containsExactly("unused-0a1b")
        assertThat(listOf(unused, unnamed, used, blank).map { it.exists() }).containsExactly(false, true, true, true).inOrder()
        assertThat(sweepModels(scratch.resolve("absent"), FORTNIGHT) { NOW }).isEmpty()
    }

    @Test
    fun `skips cleanup if the scratch directory is missing`() {
        assertThat(sweep(scratch.resolve("absent"), OWNED, DAY) { NOW }).isEmpty()
    }
}
