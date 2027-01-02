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

package com.toasttab.entangler.analyzer.spotless.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.ObjectInputStream
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile

class FreezerTest(
    @TempDir temporary: Path
) {
    private val root = temporary.resolve("freezer").createDirectories().toRealPath().toFile()
    private val fetched = temporary.resolve("fetched.jar").createFile().toRealPath().toFile()

    private fun frozen(held: Any): Pair<Freezer, Any> {
        val bytes = ByteArrayOutputStream()
        val freezer = Freezer(bytes, listOf(root.path))
        freezer.use { it.writeObject(held) }
        return freezer to ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
    }

    @Test
    fun `replaces the checkout root with a marker in file paths`() {
        val (freezer, read) = frozen(listOf(File(root, "config/rules.yml"), root, "${root.path}/.editorconfig", root.path))

        assertThat(read).isEqualTo(
            listOf(
                File("/@entangler-checkout@/config/rules.yml"),
                File("/@entangler-checkout@"),
                "/@entangler-checkout@/.editorconfig",
                "/@entangler-checkout@"
            )
        )
        assertThat(freezer.local).containsExactly("", ".editorconfig", "config/rules.yml").inOrder()
        assertThat(freezer.fetched).isEmpty()
    }

    @Test
    fun `keeps absolute paths outside the checkout and records both files and path strings as fetched`() {
        val other = File(fetched.parentFile, "other.jar")
        val (freezer, read) = frozen(listOf(fetched.path, other))

        assertThat(read).isEqualTo(listOf(fetched.path, other))
        assertThat(freezer.fetched).containsExactly(fetched.path, other.path)
        assertThat(freezer.local).isEmpty()
    }

    @Test
    fun `leaves non-path strings, missing paths and relative files unchanged`() {
        val held = listOf("ktlint", "/no/such/file.jar", File("relative.txt"), "${root.path}-sibling/a.txt")
        val (freezer, read) = frozen(held)

        assertThat(read).isEqualTo(held)
        assertThat(freezer.local).isEmpty()
        assertThat(freezer.fetched).isEmpty()
    }
}
