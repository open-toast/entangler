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

import com.github.ajalt.clikt.core.PrintMessage
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private fun sha256(text: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

class TodoTest {
    @TempDir
    lateinit var temporary: Path

    private fun tree(vararg files: Pair<String, String>): Path =
        tree(Files.createTempDirectory(temporary, "todo"), *files)

    @Test
    fun `uses the configured Android SDK for the to-do app if the path is a directory`() {
        val sdk = temporary.resolve("sdk").createDirectories()

        assertThat(todoSdk(mapOf("ANDROID_HOME" to sdk.toString()), "/home/dev")).isEqualTo(sdk.toString())
    }

    @Test
    fun `exits with SDK setup instructions if no SDK directory exists`() {
        val thrown = assertThrows<PrintMessage> { todoSdk(emptyMap(), temporary.toString()) }

        assertThat(thrown).hasMessageThat().isEqualTo("the to-do app is an Android app: set ANDROID_HOME to an Android SDK")
        assertThat(thrown.statusCode).isEqualTo(1)
        assertThat(thrown.printError).isTrue()
    }

    @Test
    fun `copies the to-do app without build outputs and commits it on the default branch main`() {
        val fixture = tree("app/Main.kt" to "main", "app/build/out" to "x", ".gradle/cache" to "x", "local.properties" to "sdk.dir=/elsewhere")
        val repository = tree("stale.txt" to "x")
        val ran = mutableListOf<List<String>>()

        todoRepository(fixture, repository, "/sdk", ran::add)

        assertThat(repository.resolve("app/Main.kt").readText()).isEqualTo("main")
        assertThat(listOf("app/build", ".gradle", "stale.txt").filter { repository.resolve(it).exists() }).isEmpty()
        assertThat(repository.resolve("local.properties").readText()).isEqualTo("sdk.dir=/sdk\n")
        assertThat(ran)
            .containsExactly(
                listOf("init", "--quiet", "--initial-branch", "main"),
                listOf("add", "--all"),
                listOf("commit", "--quiet", "--message", "The to-do app"),
                listOf("update-ref", "refs/remotes/origin/main", "HEAD"),
                listOf("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main"),
            ).inOrder()
    }

    @Test
    fun `rebuilds fixture output only when it is missing or the fixture changes`() {
        val fixture = tree("a.txt" to "1")
        val made = temporary.resolve("made")
        val stamp = temporary.resolve("stamp")
        var times = 0
        val make = {
            times++
            made.writeText("")
        }

        assertThat(remade(fixture, stamp, made, make)).isTrue()
        tree(fixture, "app/build/out" to "x", ".gradle/cache" to "x", "local.properties" to "sdk.dir=/sdk")
        assertThat(remade(fixture, stamp, made, make)).isFalse()
        fixture.resolve("a.txt").writeText("2")
        assertThat(remade(fixture, stamp, made, make)).isTrue()
        Files.delete(made)
        assertThat(remade(fixture, stamp, made, make)).isTrue()
        assertThat(times).isEqualTo(3)
    }

    @Test
    fun `a failed build leaves no fixture stamp`() {
        val fixture = tree("a.txt" to "1")
        val stamp = temporary.resolve("stamp")

        assertThrows<IllegalStateException> { remade(fixture, stamp, temporary.resolve("made")) { error("no") } }

        assertThat(stamp.exists()).isFalse()
    }

    @Test
    fun `hashes file paths and contents in order by directory path and then file name`() {
        val root = tree("b.txt" to "2", "a.txt" to "1", "app/src/Main.kt" to "4", "app-x/y.txt" to "5", "app/build.gradle.kts" to "3")
        root.resolve("empty").createDirectories()

        assertThat(hash(root)).isEqualTo(sha256("a.txt1b.txt2app/build.gradle.kts3app-x/y.txt5app/src/Main.kt4"))
    }

    @Test
    fun `excludes skipped names and their entire subtrees from the hash at any depth`() {
        val left = listOf("build/out" to "x", "app/build/deep/out" to "x", "app/local.properties" to "x")
        val root = tree("a.txt" to "1", "app/builder/b.txt" to "2", *left.toTypedArray())

        assertThat(hash(root, setOf("build", "local.properties"))).isEqualTo(sha256("a.txt1app/builder/b.txt2"))
    }

    @Test
    fun `an empty directory hashes like empty input`() {
        assertThat(hash(tree())).isEqualTo(sha256(""))
    }

    @Test
    fun `changing file contents, name or directory changes the hash`() {
        val hashes =
            listOf(
                tree("app/a.txt" to "1"),
                tree("app/a.txt" to "2"),
                tree("app/b.txt" to "1"),
                tree("lib/a.txt" to "1"),
            ).map { hash(it) }

        assertThat(hashes).containsNoDuplicates()
    }

    @Test
    fun `follows symlinks to files but skips symlinks to directories when hashing`() {
        val root = tree("real/a.txt" to "1")
        Files.createSymbolicLink(root.resolve("linked"), root.resolve("real"))
        Files.createSymbolicLink(root.resolve("real/b.txt"), root.resolve("real/a.txt"))

        assertThat(hash(root)).isEqualTo(sha256("real/a.txt1real/b.txt1"))
    }
}
