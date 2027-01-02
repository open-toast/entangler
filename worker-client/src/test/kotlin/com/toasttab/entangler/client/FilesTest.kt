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

package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

class FilesTest {
    @TempDir
    lateinit var temporary: Path

    private var trees = 0

    private fun tree(vararg files: Pair<String, String>): Path =
        tree(temporary.toRealPath().resolve("files${trees++}").createDirectories(), *files)

    @Test
    fun `copies every file and directory in the tree`() {
        val from = tree("a.txt" to "1", "app/src/Main.kt" to "2")
        from.resolve("empty").createDirectories()
        val to = from.resolveSibling("${from.name}-copy")

        copyTree(from, to)

        assertThat(to.resolve("a.txt").readText()).isEqualTo("1")
        assertThat(to.resolve("app/src/Main.kt").readText()).isEqualTo("2")
        assertThat(to.resolve("empty").listDirectoryEntries()).isEmpty()
    }

    @Test
    fun `skips matching file and directory names at any depth`() {
        val from = tree("build/out" to "x", "app/build/out" to "x", "app/local.properties" to "x", "app/builder/Kept.kt" to "kept")
        val to = from.resolveSibling("${from.name}-copy")

        copyTree(from, to, setOf("build", "local.properties"))

        assertThat(to.listDirectoryEntries().map { it.name }).containsExactly("app")
        assertThat(to.resolve("app").listDirectoryEntries().map { it.name }).containsExactly("builder")
        assertThat(to.resolve("app/builder/Kept.kt").readText()).isEqualTo("kept")
    }

    @Test
    fun `copying a file preserves its attributes`() {
        val from = tree("gradlew" to "#!/bin/sh")
        from.resolve("gradlew").toFile().setExecutable(true)
        val to = from.resolveSibling("${from.name}-copy")

        copyTree(from, to)

        assertThat(to.resolve("gradlew").isExecutable()).isTrue()
    }

    @Test
    fun `copies a single file without overwriting an existing file`() {
        val from = tree("a.txt" to "1")
        val to = from.resolve("b.txt")

        copyTree(from.resolve("a.txt"), to)

        assertThat(to.readText()).isEqualTo("1")
        assertThrows<FileAlreadyExistsException> { copyTree(from.resolve("a.txt"), to) }
    }

    @Test
    fun `deletes the entire directory tree and ignores missing paths`() {
        val root = tree("a.txt" to "1", "app/src/Main.kt" to "2")
        val kept = tree("kept.txt" to "1")
        Files.createSymbolicLink(root.resolve("link"), kept)

        deleteTree(root)
        deleteTree(root)

        assertThat(root.exists()).isFalse()
        assertThat(kept.resolve("kept.txt").exists()).isTrue()
    }

    @Test
    fun `uses the first nonempty Android SDK environment variable`() {
        assertThat(androidSdk(mapOf("ANDROID_HOME" to "/sdk/a", "ANDROID_SDK_ROOT" to "/sdk/b"), "/home/dev")).isEqualTo("/sdk/a")
        assertThat(androidSdk(mapOf("ANDROID_HOME" to "", "ANDROID_SDK_ROOT" to "/sdk/b"), "/home/dev")).isEqualTo("/sdk/b")
    }

    @Test
    fun `defaults to the SDK under the home directory`() {
        assertThat(androidSdk(emptyMap(), "/home/dev")).isEqualTo("/home/dev/Library/Android/sdk")
        assertThat(androidSdk(mapOf("ANDROID_HOME" to ""), "/home/dev")).isEqualTo("/home/dev/Library/Android/sdk")
    }
}
