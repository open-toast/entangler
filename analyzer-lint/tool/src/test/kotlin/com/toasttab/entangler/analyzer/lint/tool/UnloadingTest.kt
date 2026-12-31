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
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.net.URLClassLoader
import java.nio.file.Path
import javax.management.ObjectName

private const val LOADERS = 3
private const val DIAGNOSTICS = "com.sun.management:type=DiagnosticCommand"

class UnloadingTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `all lint class loaders are collectible after lint and its tool half close`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), LateChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probe.kt")

        val closed = List(LOADERS) { ranAndClosed(root, checks, file) }
        collect()

        assertThat(closed.count { it.get() != null }).isEqualTo(0)
    }

    /**
     * Even with age-based retention disabled, the first GC ages soft references. The heap histogram triggers a second GC
     * that clears those unused since the first.
     */
    private fun collect() {
        ManagementFactory.getMemoryMXBean().gc()
        val server = ManagementFactory.getPlatformMBeanServer()
        val _ =
            server.invoke(
                ObjectName(DIAGNOSTICS),
                "gcClassHistogram",
                arrayOf(emptyArray<String>()),
                arrayOf(Array<String>::class.java.name)
            )
    }

    private fun ranAndClosed(root: Path, checks: Path, file: Path): WeakReference<ClassLoader> {
        val made = mutableListOf<WeakReference<ClassLoader>>()
        Thread
            .ofVirtual()
            .start {
                withLint({ URLClassLoader(it, SharedParent()).also { loader -> made += WeakReference(loader) } }) { half ->
                    half.lint(root, checks, file, "MAIN")
                }
            }
            .join()
        return made.single()
    }
}
