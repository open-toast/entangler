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
import com.google.common.truth.Truth.assertWithMessage
import com.toasttab.entangler.analyzer.api.Watched
import com.toasttab.entangler.analyzer.api.held
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.engine.Loaders
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.name

private const val TOOL_SETS = 5
private const val ROUNDS = 3
private const val LOADER_LIMIT = 2
private val USERS = listOf("detekt", "detekt-tr")

class ToolSetsTest(
    @param:TempDir private val temporary: Path
) {
    private val directory = temporary.resolve("tool-sets").createDirectories()
    private val loaders = Loaders(DetektSettings::class.java)
    private val classpath =
        System.getProperty("entangler.detektJars").split(File.pathSeparator).map(Path::of) +
            System.getProperty("entangler.tools").split(File.pathSeparator).map(Path::of).filter { it.name.startsWith("analyzer-detekt-tool") }

    @Test
    fun `cycling through excess tool sets keeps the live class loader count within the limit`() {
        val made = mutableListOf<Watched>()

        repeat(ROUNDS) {
            repeat(TOOL_SETS) { set ->
                USERS.forEach { user -> analyzed(user, "tool set $set", made) }
            }
        }
        val held = held(temporary, made)

        assertThat(made.size).isEqualTo(ROUNDS * TOOL_SETS)
        assertWithMessage(held.joinToString("\n")).that(held.size).isAtMost(LOADER_LIMIT)
    }

    @Test
    fun `the isolated tool reports whether a library declares each unresolved name`() {
        val stdlib = classpath.first { it.name.startsWith("kotlin-stdlib-") }
        val settings =
            DetektSettings(
                full = true,
                errorsOnly = true,
                own = emptyList(),
                beside = emptyList(),
                configs = emptyList(),
                buildUponDefaultConfig = true,
                plugins = emptyList(),
                pluginsName = "",
                classpath = listOf(stdlib.toString()),
                friends = emptyList(),
                jvmTarget = "21",
                compiler = DetektCompiler.PLAIN,
                baseline = null,
                sought = true,
            )
        val content = "package app\n\nfun made(first: listOf, second: Gone): Int = 1\n"
        val request = ToolRequest("$directory/src/main/kotlin/app/Named.kt", content, "$directory", "naming", 2, settings)

        val errors = loaders.ask("detekt-tr", "naming", classpath) { half -> half.analyze(request).errors }

        assertThat(errors.map { it.message to it.library })
            .containsExactly("Unresolved reference 'listOf'." to true, "Unresolved reference 'Gone'." to false)
            .inOrder()
    }

    private fun analyzed(user: String, name: String, made: MutableList<Watched>) {
        val request = ToolRequest("$directory/src/main/kotlin/app/File.kt", "package app\n\nfun f() {\n}\n", "$directory", "shared", 2, SETTINGS)
        val rules =
            loaders.ask(user, name, classpath) { half ->
                val loader = half.javaClass.classLoader
                if (made.none { it.get() === loader }) {
                    made += Watched(loader)
                }
                half.analyze(request).findings.map { it.rule }
            }
        assertThat(rules).contains("EmptyFunctionBlock")
    }
}

private val SETTINGS =
    DetektSettings(
        full = false,
        errorsOnly = false,
        own = emptyList(),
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
