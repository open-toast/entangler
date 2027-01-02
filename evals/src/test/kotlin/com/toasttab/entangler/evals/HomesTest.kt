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

package com.toasttab.entangler.evals

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

class HomesTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        given.toRealPath().resolve("evals").createDirectories()

    @Test
    fun `links tools and copies properties into each stream's Gradle home and copies the cache`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = FakeMachine(directory.toString())
        val source = directory.resolve("source")
        listOf("caches/modules-1/x", "caches/modules-2/x", "caches/journal-1/x", "wrapper/x", "init.d/x").forEach { source.file(it, "") }
        source.file("gradle.properties", "org.gradle.jvmargs=-Xmx1g\n")
        directory.file("gradle/home-1/gradle.properties", "old")

        val result =
            evals(machine, places(directory))
                .test(listOf("project", "homes", "--project", project.file.toString(), "--from", source.toString()))

        val home = directory.resolve("gradle/home-1")
        assertThat(result.stdout).isEqualTo("$home\n${directory.resolve("gradle/ro")}\n")
        assertThat(machine.ran).containsExactly(
            listOf("rsync", "-a", "--exclude", "*.lock", "--exclude", "gc.properties", "$source/caches/modules-2", "$directory/gradle/ro")
        )
        assertThat(directory.resolve("gradle/ro").isDirectory()).isTrue()
        assertThat(Files.readSymbolicLink(home.resolve("wrapper"))).isEqualTo(source.resolve("wrapper"))
        assertThat(Files.readSymbolicLink(home.resolve("init.d"))).isEqualTo(source.resolve("init.d"))
        assertThat(home.resolve("jdks").exists()).isFalse()
        assertThat(home.resolve("gradle.properties").readText()).isEqualTo("org.gradle.jvmargs=-Xmx1g\n")
    }

    @Test
    fun `defaults to the user's Gradle home unless specified and preserves existing links`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = FakeMachine(directory.toString())
        directory.file(".gradle/caches/modules-2/x", "")
        directory.file(".gradle/wrapper/x", "")
        Files.createSymbolicLink(
            directory
                .resolve("gradle/home-1")
                .also {
                    Files.createDirectories(it)
                }
                .resolve("wrapper"),
            directory.resolve("elsewhere")
        )

        val result = evals(machine, places(directory)).test(listOf("project", "homes", "--project", project.file.toString()))

        assertThat(result.stderr).isEmpty()
        assertThat(machine.ran.single()[6]).isEqualTo("$directory/.gradle/caches/modules-2")
        assertThat(Files.readSymbolicLink(directory.resolve("gradle/home-1/wrapper"))).isEqualTo(directory.resolve("elsewhere"))
    }

    @Test
    fun `rejects missing caches and caches that fail to copy`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = FakeMachine(directory.toString())
        directory.file(".gradle/caches/journal-1/x", "")
        machine.answer = { Ran(23, "", "rsync: no space") }

        val none = evals(machine, places(directory)).test(listOf("project", "homes", "--project", project.file.toString()))
        directory.file(".gradle/caches/modules-2/x", "")
        val failed = evals(machine, places(directory)).test(listOf("project", "homes", "--project", project.file.toString()))

        assertThat(none.stderr).isEqualTo("$directory/.gradle has no downloaded modules to copy\n")
        assertThat(failed.stderr).isEqualTo("could not copy the dependency cache: rsync: no space\n")
        assertThat(failed.statusCode).isEqualTo(1)
    }
}
