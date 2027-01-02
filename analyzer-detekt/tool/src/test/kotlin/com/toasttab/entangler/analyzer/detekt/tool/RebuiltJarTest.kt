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
import com.intellij.openapi.vfs.StandardFileSystems
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.impl.jar.CoreJarFileSystem
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.RebuiltJars
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.Warnings
import com.toasttab.entangler.analyzer.shared.telling
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.atomic.AtomicBoolean
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

class RebuiltJarTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `a new setup sees the updated contents of a rebuilt jar`() {
        val directory = temporary.resolve("rebuilt-jar").createDirectories()
        val jar = directory.resolve("lib.jar")
        DetektTool().use { tool ->
            write(jar, directory.resolve("first"), "Api" to "public class Api { public static int one() { return 1; } }")
            val first = tool.analyze(request("first", directory, jar, "package app\n\nfun one(): Int = lib.Api.one()\n"))
            assertThat(first.errors).isEmpty()

            write(
                jar,
                directory.resolve("second"),
                "Api" to "public class Api { public static int two() { return 2; } }",
                "Added" to "public class Added { public static int three() { return 3; } }",
            )
            Files.setLastModifiedTime(jar, FileTime.from(Files.getLastModifiedTime(jar).toInstant() + Duration.ofSeconds(2)))
            val second = tool.analyze(request("second", directory, jar, "package app\n\nfun two(): Int = lib.Api.two() + lib.Added.three()\n"))
            assertThat(second.errors).isEmpty()
        }
    }

    @Test
    fun `rebuilding setup to hide a compiled copy picks up a jar rebuilt since the first setup`() {
        val directory = temporary.resolve("rebuilt-hidden").createDirectories()
        val jar = directory.resolve("lib.jar")
        val beside = directory.resolve("beside.jar")
        write(beside, directory.resolve("copies"), "StepsKt" to "public class StepsKt { public static int steps() { return 1; } }")
        val classes = listOf(directory.resolve("copies/classes").toString())
        val steps = DetektSource("src/main/kotlin/lib/Steps.kt", "package lib\n\nfun steps(): Int = 1\n")
        write(jar, directory.resolve("first"), "Api" to "public class Api { public static int one() { return 1; } }")
        DetektTool().use { tool ->
            tool.analyze(request("beside", directory, beside, "package app\n\nfun kept(): Int = 1\n"))
            val first = tool.analyze(request("hiding", directory, jar, "package app\n\nfun one(): Int = lib.Api.one()\n", more = classes))
            write(
                jar,
                directory.resolve("second"),
                "Api" to "public class Api { public static int one() { return 1; } }",
                "Added" to "public class Added { public static int three() { return 3; } }",
            )
            Files.setLastModifiedTime(jar, FileTime.from(Files.getLastModifiedTime(jar).toInstant() + Duration.ofSeconds(2)))
            val content = "package app\n\nfun two(): Int = lib.Added.three()\n"
            val second = tool.analyze(request("hiding", directory, jar, content, more = classes, own = listOf(steps)))

            assertThat(first.errors).isEmpty()
            assertThat(second.errors).isEmpty()
            assertThat(second.reused).isFalse()
        }
    }

    @Test
    fun `an unreadable jar fails the request and a new setup resolves its contents once readable`() {
        val directory = temporary.resolve("unread-jar").createDirectories()
        val jar = directory.resolve("lib.jar")
        val whole = directory.resolve("whole.jar")
        write(whole, directory.resolve("whole"), "Api" to "public class Api { public static int one() { return 1; } }")
        Files.write(jar, byteArrayOf(1, 2, 3))
        val written = Files.getLastModifiedTime(jar)
        val source = "package app\n\nfun one(): Int = lib.Api.one()\n"
        DetektTool().use { tool ->
            tool.analyze(request("beside", directory, whole, "package app\n\nfun kept(): Int = 1\n"))
            val unread = runCatching { tool.analyze(request("unread", directory, jar, source)) }
            Files.copy(whole, jar, StandardCopyOption.REPLACE_EXISTING)
            Files.setLastModifiedTime(jar, written)
            val read = tool.analyze(request("read", directory, jar, source))

            assertThat(unread.exceptionOrNull()).hasMessageThat().startsWith("$jar, a jar of the classpath, cannot be read: ")
            assertThat(read.errors).isEmpty()
        }
    }

    @Test
    fun `rereading jars during setup fails the request and the next setup succeeds`() {
        val directory = temporary.resolve("reread-jar").createDirectories()
        val jar = directory.resolve("lib.jar")
        write(jar, directory.resolve("lib"), "Api" to "public class Api { public static int one() { return 1; } }")
        val source = "package app\n\nfun made(): List<Int> = listOf(lib.Api.one())\n"
        var reading = true
        val across = { libraries: List<Any>, classpath: List<String> ->
            if (reading) {
                (VirtualFileManager.getInstance().getFileSystem(StandardFileSystems.JAR_PROTOCOL) as CoreJarFileSystem).clearHandlersCache()
            }
            Superseded(libraries, classpath)
        }
        DetektTool(InstantSource.system(), Leftovers.KNOWN, printing(), telling(), {}, across).use { tool ->
            val split = runCatching { tool.analyze(request("split", directory, jar, source)) }
            reading = false
            val whole = tool.analyze(request("split", directory, jar, source))

            assertThat(
                split.exceptionOrNull()
            ).hasMessageThat().endsWith(", a jar of the classpath, was read again while the compiler session was built")
            assertThat(whole.errors).isEmpty()
        }
    }

    @Test
    fun `an empty jar counts as readable`() {
        val directory = temporary.resolve("empty-jar").createDirectories()
        val jar = directory.resolve("empty.jar")
        JarOutputStream(jar.outputStream()).close()

        val reply = DetektTool().use { it.analyze(request("empty", directory, jar, "package app\n\nfun made(): List<Int> = listOf(1)\n")) }

        assertThat(reply.errors).isEmpty()
    }

    @Test
    fun `a setup resolves its own classpath during and after a rebuild of another setup's jar`() {
        val directory = temporary.resolve("rebuilt-beside").createDirectories()
        val steady = directory.resolve("steady.jar")
        val rebuilt = directory.resolve("rebuilt.jar")
        write(steady, directory.resolve("steady"), "Api" to "public class Api { public static int one() { return 1; } }")
        write(rebuilt, directory.resolve("rebuilt"), "Api" to "public class Api { public static int one() { return 1; } }")
        val wide = System.getProperty("java.class.path").split(File.pathSeparator).filter { it.endsWith(".jar") }
        val done = AtomicBoolean()
        DetektTool().use { tool ->
            val rebuilding =
                thread {
                    while (!done.get()) {
                        Files.setLastModifiedTime(rebuilt, FileTime.from(Files.getLastModifiedTime(rebuilt).toInstant() + Duration.ofSeconds(2)))
                        RebuiltJars.fresh(listOf(rebuilt.toString()), printing()) {}
                    }
                }
            val replies =
                try {
                    (1..ROUNDS).flatMap { round ->
                        listOf("fun made(): List<Int> = listOf(lib.Api.one())", "fun kept(): Map<Int, Int> = mapOf(lib.Api.one() to 2)")
                            .map { tool.analyze(request("steady-$round", directory, steady, "package app\n\n$it\n", more = wide)) }
                    }
                } finally {
                    done.set(true)
                    rebuilding.join()
                }

            assertThat(replies.flatMap { it.errors }).isEmpty()
            assertThat(replies.map { it.reused }).isEqualTo((1..ROUNDS).flatMap { listOf(false, true) })
        }
    }
}

private const val ROUNDS = 12

private val stdlib = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toString()

internal fun printing(): Warnings =
    Warnings(System.err::println)

internal fun request(
    setup: String,
    base: Path,
    jar: Path,
    content: String,
    relPath: String = "src/main/kotlin/app/File.kt",
    baseline: String? = null,
    beside: List<DetektSource> = emptyList(),
    errorsOnly: Boolean = false,
    compiler: DetektCompiler = DetektCompiler.PLAIN,
    more: List<String> = emptyList(),
    own: List<DetektSource> = emptyList(),
    limit: Int = 4,
): ToolRequest<DetektSettings> =
    ToolRequest(
        path = base.resolve(relPath).toString(),
        content = content,
        checkout = base.toString(),
        environment = setup,
        limit = limit,
        settings =
        DetektSettings(
            full = true,
            errorsOnly = errorsOnly,
            own = own,
            beside = beside,
            configs = emptyList(),
            buildUponDefaultConfig = true,
            plugins = emptyList(),
            pluginsName = "",
            classpath = (listOf(jar.toString(), stdlib) + more).distinct(),
            friends = emptyList(),
            jvmTarget = "21",
            compiler = compiler,
            baseline = baseline,
        ),
    )

internal fun write(jar: Path, work: Path, vararg classes: Pair<String, String>) {
    val sources = work.resolve("src/lib").createDirectories()
    val output = work.resolve("classes").createDirectories()
    val files =
        classes.map { (name, body) ->
            sources.resolve("$name.java").also { it.writeText("package lib;\n$body\n") }.toString()
        }
    val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "21", "-d", output.toString(), *files.toTypedArray())
    check(exit == 0) { "javac failed" }
    JarOutputStream(jar.outputStream()).use { out ->
        classes.forEach { (name, _) ->
            out.putNextEntry(JarEntry("lib/$name.class"))
            out.write(output.resolve("lib/$name.class").readBytes())
            out.closeEntry()
        }
    }
}
