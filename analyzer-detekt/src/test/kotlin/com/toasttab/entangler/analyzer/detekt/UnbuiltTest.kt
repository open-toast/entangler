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

package com.toasttab.entangler.analyzer.detekt

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val CONTENT =
    """package app.list

import app.Helpers.make
import app.Built
import app.other.Elsewhere
import java.util.UUID

class ListTest
"""

class UnbuiltTest {
    private val root: Path = Files.createTempDirectory("unbuilt").toRealPath()
    private val tests = root.resolve("src/test/kotlin")
    private val main = root.resolve("src/main/kotlin")
    private val classes = root.resolve("build/classes")
    private val own = file(tests, "app/list/ListTest.kt")

    private fun file(directory: Path, name: String): Path =
        directory.resolve(name).also {
            it.parent.createDirectories()
            it.writeText("")
        }

    private fun found(): List<String> =
        unbuilt(own, CONTENT, listOf(main, tests), listOf(classes)).map { root.relativize(it).toString() }

    @Test
    fun `compiles all files in a nonempty Kotlin-only source set within the file limit`() {
        val fixtures = root.resolve("src/testFixtures/kotlin")
        val first = file(fixtures, "app/Fixture.kt")
        val second = file(fixtures, "app/more/Other.kt")
        file(fixtures, "app/notes.txt")

        assertThat(wholeOf(listOf(fixtures, root.resolve("src/testFixtures/java")), 2)).containsExactly(first, second).inOrder()
        assertThat(wholeOf(listOf(fixtures), 1)).isNull()
        assertThat(wholeOf(listOf(root.resolve("src/absent")), 2)).isNull()

        file(fixtures, "app/Legacy.java")
        assertThat(wholeOf(listOf(fixtures), 5)).isNull()
    }

    @Test
    fun `matches names to files in the current package or along imports but excludes member names`() {
        val fixtures = root.resolve("src/testFixtures/java")
        file(fixtures, "app/Built.java")
        file(fixtures, "app/Helpers.kt")
        file(fixtures, "app/list/Base.java")
        file(fixtures, "app/other/Elsewhere.kt")

        assertThat(filed(CONTENT, listOf(fixtures), setOf("Built"))).isTrue()
        assertThat(filed(CONTENT, listOf(fixtures), setOf("Base"))).isTrue()
        assertThat(filed(CONTENT, listOf(fixtures), setOf("other"))).isTrue()
        assertThat(filed(CONTENT, listOf(fixtures), setOf("make"))).isFalse()
        assertThat(filed(CONTENT, listOf(fixtures), setOf("UUID", "Absent"))).isFalse()
        assertThat(filed(CONTENT, listOf(main), setOf("Built"))).isFalse()
    }

    @Test
    fun `finds imported and neighboring sources when the build has no classes for them`() {
        file(tests, "app/Helpers.kt")
        file(main, "app/other/Elsewhere.kt")
        file(tests, "app/list/Beside.kt")
        file(tests, "app/unrelated/Unrelated.kt")

        assertThat(found())
            .containsExactly("src/main/kotlin/app/other/Elsewhere.kt", "src/test/kotlin/app/Helpers.kt", "src/test/kotlin/app/list/Beside.kt")
            .inOrder()
    }

    @Test
    fun `skips sources with a compiled class or file facade`() {
        file(tests, "app/Helpers.kt")
        file(tests, "app/Built.kt")
        file(tests, "app/list/Beside.kt")
        file(classes, "app/Built.class")
        file(classes, "app/list/BesideKt.class")

        assertThat(found()).containsExactly("src/test/kotlin/app/Helpers.kt")
    }
}
