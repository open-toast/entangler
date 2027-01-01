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
import com.toasttab.entangler.analyzer.lint.tool.resolved.ResolvingChecks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private val CALLING =
    """
    package app

    import lib.deep.Stays

    fun use(): Int =
        Stays.probedBefore()
    """.trimIndent() + "\n"

private fun library(jar: Path, work: Path) {
    val source = work.resolve("lib/deep").createDirectories().resolve("Stays.java")
    source.writeText("package lib.deep;\npublic class Stays { public static int probedBefore() { return 1; } }\n")
    val classes = work.resolve("classes").createDirectories()
    val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "21", "-d", classes.toString(), source.toString())
    check(exit == 0) { "javac failed" }
    JarOutputStream(jar.outputStream()).use { out ->
        out.putNextEntry(JarEntry("lib/deep/Stays.class"))
        out.write(classes.resolve("lib/deep/Stays.class").readBytes())
        out.closeEntry()
    }
}

class UnreadJarTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `an unreadable jar fails the run and a fresh environment resolves its contents once readable`() {
        val root = temporary.toRealPath()
        val checks = checksJar(root.resolve("checks.jar"), ResolvingChecks::class.java)
        val file = root.resolve("app/src/main/kotlin/Probed.kt")
        val jar = root.resolve("lib.jar")
        Files.write(jar, byteArrayOf(1, 2, 3))
        val written = Files.getLastModifiedTime(jar)

        val (unread, read) =
            withLint { half ->
                val unread = runCatching { half.lintMain(root, checks, file, CALLING, classes = listOf(jar), environment = "unread") }
                library(jar, root.resolve("work"))
                Files.setLastModifiedTime(jar, written)
                unread to half.lintMain(root, checks, file, CALLING, classes = listOf(jar), environment = "read")
            }

        assertThat(unread.exceptionOrNull()).hasMessageThat().startsWith("$jar, a jar of the classpath, cannot be read: ")
        assertThat(read.reused).isFalse()
        assertThat(told(read, "ResolvesNames")).containsExactly("6 probedBefore() is a method")
    }
}
