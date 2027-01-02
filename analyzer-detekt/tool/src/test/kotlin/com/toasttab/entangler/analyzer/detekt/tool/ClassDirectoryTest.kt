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

package com.toasttab.entangler.analyzer.detekt.tool

import com.google.common.truth.Truth.assertThat
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

private val USING_BEFORE =
    """
    package app

    import lib.deep.GONE
    import lib.deep.before
    import lib.deep.gone

    fun use(): Int = gone() + GONE + before()
    """.trimIndent() + "\n"

private val USING_AFTER =
    """
    package app

    import lib.deep.ADDED
    import lib.deep.after

    fun use(): Int = ADDED + after()
    """.trimIndent() + "\n"

private val stdlib = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toString()

private fun kotlinClasses(work: Path, classes: Path, vararg files: Pair<String, String>) {
    val sources = work.createDirectories()
    val written = files.map { (name, declarations) -> sources.resolve(name).also { it.writeText("package lib.deep\n\n$declarations\n") } }
    val arguments = listOf("-d", classes.toString(), "-no-stdlib", "-cp", stdlib, "-module-name", "lib") + written.map { it.toString() }
    val exit = K2JVMCompiler().exec(System.err, *arguments.toTypedArray())
    check(exit == ExitCode.OK) { "kotlinc ended with $exit" }
}

class ClassDirectoryTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `a new detekt setup resolves the current classes after a class directory is rebuilt`() {
        val directory = temporary.resolve("class-directory").createDirectories()
        val classes = directory.resolve("classes")
        kotlinClasses(
            directory.resolve("first"),
            classes,
            "Gone.kt" to "const val GONE = 1\n\nfun gone(): Int = GONE",
            "Stays.kt" to "fun before(): Int = 2",
        )
        DetektTool().use { tool ->
            val before = tool.analyze(request("first", directory, classes, USING_BEFORE))
            classes.resolve("lib/deep/GoneKt.class").deleteExisting()
            kotlinClasses(
                directory.resolve("second"),
                classes,
                "Stays.kt" to "fun after(): Int = 3",
                "Added.kt" to "const val ADDED = 4",
            )
            val after = tool.analyze(request("second", directory, classes, USING_AFTER))
            val gone = tool.analyze(request("second", directory, classes, USING_BEFORE))

            assertThat(before.errors).isEmpty()
            assertThat(after.errors).isEmpty()
            assertThat(after.reused).isFalse()
            assertThat(gone.errors.filter { it.line == 7 }.map { it.message })
                .containsExactly("Unresolved reference 'gone'.", "Unresolved reference 'GONE'.", "Unresolved reference 'before'.")
        }
    }
}
