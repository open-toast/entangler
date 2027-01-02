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
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.telling
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.InstantSource
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private const val COMPOSE = "androidx.compose.compiler.plugins.kotlin"
private const val IMPORT = "import androidx.compose.runtime.Composable\n\n"
private const val WIDGETS = "package app\n\n$IMPORT@Composable\nfun Label(text: String) {\n}\n"
private const val SCREEN =
    "package app\n\n$IMPORT@Composable\nfun Screen() {\n    Label(\"a\")\n    Row { Label(\"b\") }\n}\n\n" +
        "@Composable\nfun Row(content: @Composable () -> Unit) {\n    content()\n}\n"
private const val PLAIN = "\nfun plain() {\n    Label(\"c\")\n}\n"
private const val WRONG = "\nfun wrong(): Int = \"\"\n"
private const val PART_HEADER = "@file:JvmName(\"Parts\")\n@file:JvmMultifileClass\n\npackage app\n\n"
private const val FRAMES = PART_HEADER + "$IMPORT@Composable\nfun Frame(content: @Composable () -> Unit) {\n    content()\n}\n"
private const val FRAMED = "package app\n\n$IMPORT@Composable\nfun Framed() {\n    Frame { Inner() }\n}\n\n@Composable\nfun Inner() {\n}\n"
private const val PARTED =
    PART_HEADER + "$IMPORT@Composable\nfun Parted() {\n    Slot { Leaf() }\n}\n\n" +
        "@Composable\nfun Slot(content: @Composable () -> Unit) {\n    content()\n}\n\n@Composable\nfun Leaf() {\n}\n"
private const val SCREEN_PATH = "src/main/kotlin/app/Screen.kt"
private const val OUTSIDE = "COMPOSABLE_INVOCATION"

private val stdlib = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toString()
private val runtime = Path.of(System.getProperty("entangler.composeRuntime"))
private val compose = System.getProperty("entangler.composePlugin")
private val widgets = listOf(DetektSource("src/main/kotlin/app/Widgets.kt", WIDGETS))
private val frames = listOf(DetektSource("src/main/kotlin/app/Frames.kt", FRAMES))

private fun compiled(base: Path, name: String, vararg files: Pair<String, String>): Path {
    val work = base.resolve("$name-src").createDirectories()
    val written = files.map { (file, content) -> work.resolve(file).also { it.writeText(content) } }
    val classes = base.resolve(name)
    val arguments =
        listOf("-d", classes.toString(), "-no-stdlib", "-cp", "$runtime:$stdlib", "-module-name", name) + written.map { it.toString() }
    check(K2JVMCompiler().exec(System.err, *arguments.toTypedArray()) == ExitCode.OK) { "kotlinc failed" }
    return classes
}

private class CompiledCompose(
    val base: Path
) {
    val copies: Path by lazy { compiled(base, "copies", "Widgets.kt" to WIDGETS, "Screen.kt" to SCREEN) }
    val parts: Path by lazy { compiled(base, "parts", "Frames.kt" to FRAMES, "Parted.kt" to PARTED) }
    val copiesJar: Path by lazy {
        val jar = base.resolve("copies.jar")
        JarOutputStream(jar.outputStream()).use { zip ->
            Files.walk(copies).use { files ->
                files.filter { it.isRegularFile() }.forEach { file ->
                    zip.putNextEntry(JarEntry(copies.relativize(file).joinToString("/")))
                    zip.write(file.readBytes())
                    zip.closeEntry()
                }
            }
        }
        jar
    }
}

private lateinit var compiled: CompiledCompose

private fun loading(hiding: (List<Any>, List<String>) -> Superseded = ::Superseded): DetektTool =
    DetektTool(InstantSource.system(), Leftovers.KNOWN, printing(), telling(), {}, hiding)

private fun DetektTool.ask(
    setup: String,
    content: String,
    against: Path,
    path: String = SCREEN_PATH,
    plugin: String? = compose,
    own: List<DetektSource> = widgets,
    beside: List<DetektSource> = emptyList(),
    errorsOnly: Boolean = false,
): ToolReply {
    val compiler = DetektCompiler(null, null, emptyList(), listOfNotNull(plugin), emptyList(), true)
    val more = listOf(against.toString())
    return analyze(
        request(
            setup,
            compiled.base,
            runtime,
            content,
            path,
            own = own,
            beside = beside,
            compiler = compiler,
            more = more,
            errorsOnly = errorsOnly,
        )
    )
}

private fun kinds(reply: ToolReply): List<String> =
    reply.errors.map { it.kind }.distinct()

class ComposeTest {
    @Test
    fun `production loads Compose and reports a Compose-only error`() {
        val (clean, outside) =
            DetektTool().use { it.ask("product", SCREEN, compiled.copies) to it.ask("product", SCREEN + PLAIN, compiled.copies) }

        assertThat(clean.errors).isEmpty()
        assertThat(clean.note).isNull()
        assertThat(kinds(outside)).contains(OUTSIDE)
        assertThat(outside.doubt).isNull()
        assertThat(outside.unchecked).isEmpty()
    }

    @Test
    fun `reports compiler errors when the Compose jar has no registrar the compiler uses`() {
        val former = plugin(shared, "compose-former", COMPOSE, "", processes = COMPOSE, service = FORMER_REGISTRAR)

        val (wrong, outside) =
            DetektTool().use {
                it.ask("former", SCREEN + WRONG, compiled.copies, plugin = former) to
                    it.ask("former", SCREEN + PLAIN, compiled.copies, plugin = former)
            }

        assertThat(kinds(wrong)).containsExactly("RETURN_TYPE_MISMATCH")
        assertThat(wrong.note).startsWith("the compiler plugin $COMPOSE was not loaded (its jar lists no registrar that the Kotlin compiler ")
        assertThat(wrong.doubt).isNull()
        assertThat(outside.errors).isEmpty()
        assertThat(outside.unchecked).containsExactly("compiler errors of the compiler plugin $COMPOSE")
    }

    @Test
    fun `reports compiler errors when the Compose registrar cannot return its id`() {
        val untold = plugin(shared, "compose-untold", COMPOSE, "", tells = NO_ID, processes = COMPOSE)

        val wrong = DetektTool().use { it.ask("untold", SCREEN + WRONG, compiled.copies, plugin = untold) }

        assertThat(kinds(wrong)).containsExactly("RETURN_TYPE_MISMATCH")
        assertThat(wrong.note).isNull()
        assertThat(wrong.doubt).isNull()
    }

    @Test
    fun `Compose compiles a file also in a jar and flags composable calls from non-composable functions`() {
        loading().use { tool ->
            val clean = tool.ask("jar", SCREEN, compiled.copiesJar)
            val again = tool.ask("jar", SCREEN + "\n", compiled.copiesJar)
            val outside = tool.ask("jar", SCREEN + PLAIN, compiled.copiesJar)

            assertThat(clean.errors).isEmpty()
            assertThat(clean.note).isNull()
            assertThat(listOf(clean.reused, again.reused)).containsExactly(false, true).inOrder()
            assertThat(again.errors).isEmpty()
            assertThat(kinds(outside)).contains(OUTSIDE)
            assertThat(outside.errors.map { it.line }.distinct()).containsExactly(16, 17)
            assertThat(outside.doubt).isNull()
        }
    }

    @Test
    fun `Compose compiles multifile targets, task sources and siblings alongside their compiled copy`() {
        loading().use { tool ->
            val target = tool.ask("part", PARTED, compiled.parts, path = "src/main/kotlin/app/Parted.kt", own = frames)
            val own = tool.ask("own", FRAMED, compiled.parts, path = "src/main/kotlin/app/Framed.kt", own = frames)
            val beside = tool.ask("beside", FRAMED, compiled.parts, path = "src/main/kotlin/app/Framed.kt", own = emptyList(), beside = frames)

            assertThat(listOf(target, own, beside).flatMap { it.errors }).isEmpty()
            assertThat(listOf(target, own, beside).map { it.outcome.toString() }).containsExactly("TOLD", "TOLD", "TOLD")
        }
    }

    @Test
    fun `checking only compiler errors reports Compose errors only when the plugin is loaded`() {
        loading().use { tool ->
            val outside = tool.ask("errors", SCREEN + PLAIN, compiled.copies, errorsOnly = true)
            val clean = tool.ask("errors", SCREEN, compiled.copies, errorsOnly = true)
            val without = tool.ask("bare", SCREEN + PLAIN, compiled.copies, plugin = null, errorsOnly = true)

            assertThat(kinds(outside)).contains(OUTSIDE)
            assertThat(outside.findings).isEmpty()
            assertThat(clean.errors).isEmpty()
            assertThat(without.errors).isEmpty()
        }
    }

    @Test
    fun `if libraries cannot be filtered, notes that Compose was skipped and reports only compiler errors`() {
        val blind = { _: List<Any>, classpath: List<String> -> Superseded(listOf(Any()), classpath) }

        val (outside, wrong) =
            loading(blind).use { it.ask("blind", SCREEN + PLAIN, compiled.copies) to it.ask("blind", SCREEN + WRONG, compiled.copies) }

        val said =
            "the compiler plugin $COMPOSE was not loaded (the setup cannot keep the compiled copies of source files from its " +
                "classpath), so the compiler errors it adds are not told"
        assertThat(outside.errors).isEmpty()
        assertThat(outside.note).contains(said)
        assertThat(outside.unchecked).contains("compiler errors of the compiler plugin $COMPOSE")
        assertThat(outside.doubt).isNull()
        assertThat(kinds(wrong)).containsExactly("RETURN_TYPE_MISMATCH")
        assertThat(wrong.doubt).isNull()
    }

    @Test
    fun `reports that Compose failed to register and reports compiler errors without marking them uncertain`() {
        val broken = plugin(shared, "compose-broken", COMPOSE, OTHER_COMPILER)

        val wrong = loading().use { it.ask("broken", SCREEN + WRONG, compiled.copies, plugin = broken) }

        assertThat(kinds(wrong)).containsExactly("RETURN_TYPE_MISMATCH")
        assertThat(wrong.note)
            .isEqualTo(
                "the compiler plugin $COMPOSE was not loaded (java.lang.NoSuchMethodError: made for another compiler), " +
                    "so the compiler errors it adds are not told"
            )
        assertThat(wrong.doubt).isNull()
    }

    @Test
    fun `if Compose fails on first use, reports the file's error and skips Compose from then on`() {
        val registers = "storage.registerExtension(FirExtensionRegistrarAdapter.Companion, new Later());"
        val later = plugin(shared, "compose-later", COMPOSE, registers, FAILS_LATER)

        val (first, second) =
            loading().use {
                it.ask("later", SCREEN + WRONG, compiled.copies, plugin = later) to
                    it.ask("later", SCREEN, compiled.copies, plugin = later)
            }

        assertThat(kinds(first)).containsExactly("RETURN_TYPE_MISMATCH")
        assertThat(
            first.note
        ).startsWith("the compiler plugin $COMPOSE was not loaded (a request failed with the compile task's plugins loaded: ")
        assertThat(first.note).endsWith("so the compiler errors it adds are not told")
        assertThat(first.doubt).isNull()
        assertThat(second.errors).isEmpty()
        assertThat(second.reused).isTrue()
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun compile() {
            compiled = CompiledCompose(shared)
        }
    }
}
