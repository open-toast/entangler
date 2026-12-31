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
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.engine.Loaders
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import javax.management.ObjectName
import kotlin.io.path.name

private const val TOOL_SETS = 5
private const val ROUNDS = 3
private const val LOADER_LIMIT = 2
private const val DIAGNOSTICS = "com.sun.management:type=DiagnosticCommand"
private val USERS = listOf("detekt", "detekt-tr")

class ToolSetsTest {
    private val directory = Files.createTempDirectory("tool-sets")
    private val loaders = Loaders(DetektSettings::class.java)
    private val classpath =
        System.getProperty("entangler.detektJars").split(File.pathSeparator).map(Path::of) +
            System.getProperty("entangler.tools").split(File.pathSeparator).map(Path::of).filter { it.name.startsWith("analyzer-detekt-tool") }

    @Test
    fun `cycling through excess tool sets keeps the live class loader count within the limit`() {
        val made = mutableListOf<WeakReference<ClassLoader>>()

        repeat(ROUNDS) {
            repeat(TOOL_SETS) { set ->
                USERS.forEach { user -> analyzed(user, "tool set $set", made) }
            }
        }
        collect()

        assertThat(made.size).isEqualTo(ROUNDS * TOOL_SETS)
        assertThat(made.count { it.get() != null }).isAtMost(LOADER_LIMIT)
    }

    private fun analyzed(user: String, name: String, made: MutableList<WeakReference<ClassLoader>>) {
        val request = ToolRequest("$directory/src/main/kotlin/app/File.kt", "package app\n\nfun f() {\n}\n", "$directory", "shared", 2, SETTINGS)
        val rules =
            loaders.ask(user, name, classpath) { half ->
                val loader = half.javaClass.classLoader
                if (made.none { it.get() === loader }) {
                    made += WeakReference(loader)
                }
                half.analyze(request).findings.map { it.rule }
            }
        assertThat(rules).contains("EmptyFunctionBlock")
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
}

private val SETTINGS =
    DetektSettings(
        full = false,
        errorsOnly = false,
        beside = emptyList(),
        configs = emptyList(),
        buildUponDefaultConfig = true,
        plugins = emptyList(),
        pluginsName = "",
        classpath = emptyList(),
        friends = emptyList(),
        jvmTarget = "21",
        compiler = DetektCompiler.PLAIN,
        baseline = null,
    )
