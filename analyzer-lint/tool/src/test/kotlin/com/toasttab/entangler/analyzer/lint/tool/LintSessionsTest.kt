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

package com.toasttab.entangler.analyzer.lint.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.lint.tool.late.LateChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration

class LintSessionsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `counts the lint environment, keeps it on trim while recently used and closes it on release`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), LateChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probe.kt")

        val counts =
            withLint { half ->
                val before = half.count()
                half.lint(root, checks, file, "MAIN")
                val kept = half.count()
                val trimmed = half.trim(Duration.ofDays(1))
                val left = half.count()
                val released = half.release(listOf("app", "never built"))
                listOf(before, kept, trimmed, left, released, half.count())
            }

        assertThat(counts).containsExactly(0, 1, 0, 1, 1, 0).inOrder()
    }

    @Test
    fun `reuses the lint environment after successful cleanup and closes it if cleanup fails`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), LateChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probe.kt")
        val content = "class Probe\n"

        val known =
            withLint { half ->
                half.lintMain(root, checks, file, content)
                listOf(half.lintMain(root, checks, file, content).reused, half.count())
            }
        val unknown =
            withLint(half = Unknowing::class.java.name) { half ->
                half.lintMain(root, checks, file, content)
                listOf(half.lintMain(root, checks, file, content).reused, half.count())
            }

        assertThat(known).containsExactly(true, 1).inOrder()
        assertThat(unknown).containsExactly(false, 0).inOrder()
    }
}
