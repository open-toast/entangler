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
import com.toasttab.entangler.analyzer.api.Watched
import com.toasttab.entangler.analyzer.api.held
import com.toasttab.entangler.analyzer.lint.tool.late.LateChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Path

private const val LOADERS = 3

class UnloadingTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `closing the lint tool half and its class loader releases the loader`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), LateChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probe.kt")

        val closed = List(LOADERS) { ranAndClosed(root, checks, file) }

        assertThat(held(temporary, closed)).isEmpty()
    }

    private fun ranAndClosed(root: Path, checks: Path, file: Path): Watched {
        val made = mutableListOf<Watched>()
        Thread
            .ofVirtual()
            .start {
                withLint({ URLClassLoader(it, SharedParent()).also { loader -> made += Watched(loader) } }) { half ->
                    half.lint(root, checks, file, "MAIN")
                }
            }
            .join()
        return made.single()
    }
}
