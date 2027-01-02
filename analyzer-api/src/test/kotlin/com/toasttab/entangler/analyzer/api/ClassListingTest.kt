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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

private const val WRITTEN = 1_700_000_000_000L
private val LONG_AFTER: Instant = Instant.ofEpochMilli(WRITTEN + 60_000)
private val JUST_AFTER: Instant = Instant.ofEpochMilli(WRITTEN + 1_000)

private class Compiled(
    directory: Path
) {
    val classes: Path = directory.createDirectories().toRealPath().resolve("classes")
    val nested: Path = classes.resolve("app/deep")
    val kept: Path = write("app/deep/Kept.class", "kept")
    val gone: Path = write("app/deep/Gone.class", "gone")
    val marker: Path = write("META-INF/app.kotlin_module", "module")

    init {
        write("META-INF/MANIFEST.MF", "manifest")
        settle()
    }

    fun write(relPath: String, holds: String, at: Long = WRITTEN): Path =
        classes.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText(holds)
            Files.setLastModifiedTime(it, FileTime.fromMillis(at))
        }

    fun settle() {
        Files.walk(classes).use { files ->
            files.filter(Files::isDirectory).forEach { Files.setLastModifiedTime(it, FileTime.fromMillis(WRITTEN)) }
        }
    }

    fun listed(now: Instant = LONG_AFTER): ClassListing =
        ClassListing.of(listOf(classes), now)
}

class ClassListingTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `an unchanged class directory keeps its listing current and produces the same fingerprint`() {
        val compiled = Compiled(temporary)
        val listed = compiled.listed()

        assertThat(listed.current()).isTrue()
        assertThat(listed.changed()).isNull()
        assertThat(compiled.listed(JUST_AFTER).current()).isTrue()
        assertThat(compiled.listed().contents).isEqualTo(listed.contents)
        assertThat(compiled.listed()).isEqualTo(listed)
    }

    @Test
    fun `deleting a nested class file invalidates the listing and changes its key`() {
        val compiled = Compiled(temporary)
        val listed = compiled.listed()

        compiled.gone.deleteExisting()

        assertThat(listed.current()).isFalse()
        assertThat(listed.changed()).isEqualTo(compiled.classes)
        assertThat(compiled.listed().contents).isNotEqualTo(listed.contents)
    }

    @Test
    fun `adding a class in a nested or new package invalidates the listing and changes its key`() {
        val added = Compiled(temporary.resolve("added"))
        val packaged = Compiled(temporary.resolve("packaged"))
        val listings = listOf(added.listed(), packaged.listed())

        added.write("app/deep/Added.class", "added")
        packaged.write("app/other/Added.class", "added")

        assertThat(listings.map { it.current() }).containsExactly(false, false)
        assertThat(listOf(added.listed(), packaged.listed()).map { it.contents }).containsNoneIn(listings.map { it.contents })
    }

    @Test
    fun `rewriting a module marker changes the listing key even if directory timestamps stay the same`() {
        val compiled = Compiled(temporary)
        val listed = compiled.listed()

        Files.setLastModifiedTime(compiled.marker, FileTime.fromMillis(WRITTEN + 9_000))

        assertThat(listed.current()).isFalse()
        assertThat(compiled.listed().contents).isNotEqualTo(listed.contents)
    }

    @Test
    fun `rewriting a class in place changes the directory fingerprint`() {
        val compiled = Compiled(temporary)
        val listed = compiled.listed()

        Files.setLastModifiedTime(compiled.kept, FileTime.fromMillis(WRITTEN + 9_000))
        val later = compiled.listed()
        compiled.write("app/deep/Kept.class", "longer", WRITTEN + 9_000)
        compiled.settle()

        assertThat(later.contents).isNotEqualTo(listed.contents)
        assertThat(compiled.listed().contents).isNotIn(listOf(listed.contents, later.contents))
        assertThat(listed.current()).isFalse()
    }

    @Test
    fun `detects a same-size class replacement with unchanged file and directory mtimes`() {
        val compiled = Compiled(temporary)
        val listed = compiled.listed()

        val replacement = compiled.write("app/deep/Kept.class.new", "tpek")
        Files.move(replacement, compiled.kept, StandardCopyOption.ATOMIC_MOVE)
        compiled.settle()

        assertThat(listed.current()).isFalse()
        assertThat(compiled.listed().contents).isNotEqualTo(listed.contents)
    }

    @Test
    fun `trusts a directory listing only after 2 s without changes`() {
        val compiled = Compiled(temporary)
        val written = Instant.now()

        assertThat(ClassListing.of(listOf(compiled.classes), written).unsettled).isEqualTo(compiled.classes)
        assertThat(ClassListing.of(listOf(compiled.classes), written.plusSeconds(1)).unsettled).isEqualTo(compiled.classes)
        assertThat(ClassListing.of(listOf(compiled.classes), written.plusSeconds(60)).unsettled).isNull()
        assertThat(ClassListing.of(listOf(compiled.classes.resolveSibling("unbuilt")), written).unsettled).isNull()
    }

    @Test
    fun `reports that the listing settles 2 s after the last change to any unsettled entry`() {
        val began = Instant.now()
        val first = Compiled(temporary.resolve("first"))
        val second = Compiled(temporary.resolve("second"))
        val written = Instant.now()

        val both = ClassListing.of(listOf(first.classes, second.classes), written)

        assertThat(both.settles).isGreaterThan(began.plusSeconds(1))
        assertThat(both.settles).isAtMost(written.plusSeconds(2))
        assertThat(both.settles).isAtLeast(ClassListing.of(listOf(first.classes), written).settles)
        assertThat(ClassListing.of(listOf(first.classes, second.classes), written.plusSeconds(60)).settles).isNull()
    }

    @Test
    fun `without ctime the listing uses sizes and mtimes but never trusts the directory`() {
        val archive = temporary.resolve("classes.zip")
        FileSystems.newFileSystem(archive, mapOf("create" to "true")).use { files ->
            val classes = files.getPath("/classes")
            classes.resolve("app").createDirectories().resolve("Kept.class").writeText("kept")
            val listed = ClassListing.of(listOf(classes), LONG_AFTER)

            val before = listed.current()
            classes.resolve("app/Kept.class").writeText("longer")

            assertThat(before).isTrue()
            assertThat(listed.current()).isFalse()
            assertThat(listed.unsettled).isEqualTo(classes)
            assertThat(listed.settles).isNull()
        }
    }

    @Test
    fun `detects a class added in the same clock tick as the listing despite an unchanged directory timestamp`() {
        val compiled = Compiled(temporary)
        val listed = compiled.listed(JUST_AFTER)

        compiled.write("app/deep/Added.class", "added")
        compiled.settle()

        assertThat(listed.current()).isFalse()
    }

    @Test
    fun `tracks a non-directory entry until a build turns it into a directory`() {
        val compiled = Compiled(temporary)
        val unbuilt = compiled.classes.resolveSibling("unbuilt")
        val file = compiled.classes.resolveSibling("classes.txt").also { it.writeText("no directory") }
        val listed = ClassListing.of(listOf(compiled.classes, unbuilt, file), LONG_AFTER)

        val before = listed.current()
        unbuilt.resolve("app").createDirectories().resolve("New.class").writeText("new")

        assertThat(before).isTrue()
        assertThat(listed.current()).isFalse()
    }

    @Test
    fun `deleting a class directory invalidates its listing`() {
        val compiled = Compiled(temporary)
        val listed = compiled.listed()

        compiled.classes.toFile().deleteRecursively()

        assertThat(listed.current()).isFalse()
        assertThat(compiled.listed().current()).isTrue()
    }

    @Test
    fun `a combined listing stays current only while both listings do`() {
        val one = Compiled(temporary.resolve("one"))
        val other = Compiled(temporary.resolve("other"))
        val both = one.listed() + other.listed()

        val before = both.current()
        other.gone.deleteExisting()

        assertThat(before).isTrue()
        assertThat(both.current()).isFalse()
        assertThat(both.contents).isNotIn(listOf(one.listed().contents, other.listed().contents))
        assertThat(one.listed().contents).isNotEqualTo(other.listed().contents)
    }

    @Test
    fun `distinguishes packages with unreadable directories or files from empty packages`() {
        val compiled = Compiled(temporary)
        val before = compiled.listed().contents

        Files.setPosixFilePermissions(compiled.nested, PosixFilePermissions.fromString("--x------"))
        val unlisted = compiled.listed().contents
        Files.setPosixFilePermissions(compiled.nested, PosixFilePermissions.fromString("r--------"))
        val unread = compiled.listed().contents
        Files.setPosixFilePermissions(compiled.nested, PosixFilePermissions.fromString("rwx------"))
        compiled.kept.deleteExisting()
        compiled.gone.deleteExisting()

        assertThat(listOf(before, unlisted, unread, compiled.listed().contents).distinct()).hasSize(4)
    }
}
