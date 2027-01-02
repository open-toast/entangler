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
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private val allOpen = System.getProperty("entangler.compilerPlugin")

private const val OPENED = "package app\n\n@lib.Open\nclass Base\n\nclass Derived : Base()\n\nfun f() {\n}\n"
private const val UNRESOLVED = "package app\n\nfun f() {\n}\n\nfun g(): Int = missing()\n"
private const val UNIMPLEMENTED = "package app\n\ninterface Stored {\n    fun store()\n}\n\nclass Tip : Stored\n\nfun f() {\n}\n"

private const val CLEAN = "package app\n\nfun f() {\n}\n"

private const val REGISTRAR = "org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar"
internal const val FORMER_REGISTRAR = "org.jetbrains.kotlin.compiler.plugin.ComponentRegistrar"
private const val PROCESSOR = "org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor"
private const val PARCELIZE = "org.jetbrains.kotlin.parcelize"
internal const val OTHER_COMPILER = "throw new NoSuchMethodError(\"made for another compiler\");"
internal const val NO_ID = "throw new AbstractMethodError(\"getPluginId\");"
private const val PLUGIN_LOADS = "entangler.test.plugin.loads"
private const val UNKNOWN = "and the compiler errors it would add or remove are not known"

internal fun plugin(
    directory: Path,
    name: String,
    id: String,
    registers: String,
    extra: String = "",
    tells: String = "return \"$id\";",
    processes: String? = null,
    service: String = REGISTRAR,
): String {
    val work = directory.resolve(name).createDirectories()
    val source =
        work.resolve("Plugin.java").also {
            it.writeText(
                """
                import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar;
                import org.jetbrains.kotlin.config.CompilerConfiguration;
                import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar;
                import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrarAdapter;

                public class Plugin extends CompilerPluginRegistrar {
                    public String getPluginId() { $tells }
                    public boolean getSupportsK2() { return true; }
                    public void registerExtensions(ExtensionStorage storage, CompilerConfiguration configuration) {
                        $registers
                    }
                    $extra
                }
                """.trimIndent()
            )
        }
    val processor =
        work.resolve("Processor.java").also {
            it.writeText(
                """
                import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption;
                import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor;

                public class Processor implements CommandLineProcessor {
                    public String getPluginId() { return "$processes"; }
                    public java.util.Collection<AbstractCliOption> getPluginOptions() { return java.util.Collections.emptyList(); }
                }
                """.trimIndent()
            )
        }
    val bundled =
        work.resolve("PsiElement.java").also {
            it.writeText("package org.jetbrains.kotlin.com.intellij.psi;\npublic interface PsiElement {}\n")
        }
    val output = work.resolve("classes").createDirectories()
    val classpath = System.getProperty("java.class.path")
    val sources = arrayOf(source.toString(), processor.toString(), bundled.toString())
    val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", classpath, "-d", output.toString(), *sources)
    check(exit == 0) { "javac failed" }
    val made = work.resolve("plugin.jar")
    JarOutputStream(made.outputStream()).use { out ->
        Files.list(output).use { listed -> listed.filter { it.isRegularFile() }.toList() }.forEach { compiled ->
            out.putNextEntry(JarEntry(compiled.fileName.toString()))
            out.write(compiled.readBytes())
            out.closeEntry()
        }
        val services = listOfNotNull("$service" to "Plugin", processes?.let { PROCESSOR to "Processor" })
        services.forEach { (listed, implementation) ->
            out.putNextEntry(JarEntry("META-INF/services/$listed"))
            out.write("$implementation\n".toByteArray())
            out.closeEntry()
        }
    }
    return made.toString()
}

internal const val FAILS_LATER =
    """
    public static class Later extends FirExtensionRegistrar {
        protected void configurePlugin(FirExtensionRegistrar.ExtensionRegistrarContext context) {
            throw new NoSuchMethodError("made for another compiler");
        }
    }
    """

private fun compiler(plugins: List<String>, options: List<String> = emptyList(), whole: Boolean = true, arguments: List<String> = emptyList()) =
    DetektCompiler(null, null, arguments, plugins, options, whole)

class CompilerPluginsTest(
    @TempDir temporary: Path
) {
    private val directory = temporary.resolve("compiler-plugins").createDirectories()
    private val jar =
        directory.resolve("lib.jar").also {
            write(it, directory.resolve("work"), "Open" to "public @interface Open {}", "Experimental" to "public class Experimental {}")
        }

    private fun request(setup: String, content: String, compiler: DetektCompiler) =
        request(setup, directory, jar, content, compiler = compiler)

    @Test
    fun `compiles with the compile task's plugin and applies its options`() {
        DetektTool().use { tool ->
            val plain = tool.analyze(request("plain", OPENED, DetektCompiler.PLAIN))
            val unset = tool.analyze(request("unset", OPENED, compiler(listOf(allOpen))))
            val option = "plugin:org.jetbrains.kotlin.allopen:annotation=lib.Open"
            val opened = tool.analyze(request("opened", OPENED, compiler(listOf(allOpen), listOf(option))))

            assertThat(plain.errors.map { it.kind }).containsExactly("FINAL_SUPERTYPE")
            assertThat(unset.errors.map { it.kind }).containsExactly("FINAL_SUPERTYPE")
            assertThat(opened.errors).isEmpty()
            assertThat(opened.findings.map { it.rule }).contains("EmptyFunctionBlock")
        }
    }

    @Test
    fun `uses the compile task's compiler arguments`() {
        DetektTool().use { tool ->
            val marked =
                "package app\n\n@RequiresOptIn\nannotation class Risky\n\n@Risky\nfun risky(): Int = 1\n\nfun f(): Int = risky()\n"

            val plain = tool.analyze(request("no opt-in", marked, DetektCompiler.PLAIN))
            val opted = tool.analyze(request("opt-in", marked, compiler(emptyList(), arguments = listOf("-opt-in", "app.Risky,app.Other"))))
            val strict = compiler(emptyList(), arguments = listOf("-Xexplicit-api=strict"))
            val explicit = tool.analyze(request("explicit", "package app\n\nfun f(): Int = 1\n", strict))

            assertThat(plain.errors.map { it.kind }).containsExactly("OPT_IN_USAGE_ERROR")
            assertThat(opted.errors).isEmpty()
            assertThat(explicit.errors.map { it.kind }).containsExactly("NO_EXPLICIT_VISIBILITY_IN_API_MODE")
        }
    }

    @Test
    fun `reports why an unknown plugin failed to load and keeps all compiler errors`() {
        val broken = plugin(directory, "broken", "app.broken", OTHER_COMPILER)
        val said = "the compiler plugin app.broken was not loaded (java.lang.NoSuchMethodError: made for another compiler), $UNKNOWN"
        DetektTool().use { tool ->
            val reply = tool.analyze(request("broken", UNRESOLVED, compiler(listOf(broken))))
            val clean = tool.analyze(request("broken", CLEAN, compiler(listOf(broken))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(reply.findings).isEmpty()
            assertThat(reply.doubt).isEqualTo(said)
            assertThat(clean.errors).isEmpty()
            assertThat(clean.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(clean.note).isEqualTo(said)
            assertThat(clean.unchecked).containsExactly("compiler errors of the compiler plugin app.broken")
            assertThat(clean.reused).isTrue()
        }
    }

    @Test
    fun `lists no missing plugins or doubts when all plugins load`() {
        DetektTool().use { tool ->
            val reply = tool.analyze(request("loaded", UNRESOLVED, compiler(listOf(allOpen))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(reply.note).isNull()
            assertThat(reply.unchecked).isEmpty()
            assertThat(reply.doubt).isNull()
        }
    }

    @Test
    fun `a missing Parcelize plugin explains only unimplemented members`() {
        val parcelize = plugin(directory, "parcelize", PARCELIZE, OTHER_COMPILER)
        DetektTool().use { tool ->
            val unimplemented = tool.analyze(request("parcelize", UNIMPLEMENTED, compiler(listOf(parcelize))))
            val unresolved = tool.analyze(request("parcelize", UNRESOLVED, compiler(listOf(parcelize))))
            val plain = tool.analyze(request("plain", UNIMPLEMENTED, DetektCompiler.PLAIN))

            assertThat(unimplemented.errors).isEmpty()
            assertThat(unimplemented.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(unimplemented.unchecked).containsExactly("compiler errors of the compiler plugin $PARCELIZE")
            assertThat(unimplemented.note).endsWith("so the compiler errors it adds are not told")
            assertThat(unresolved.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(unresolved.doubt).isNull()
            assertThat(plain.errors.map { it.kind }).containsExactly("ABSTRACT_MEMBER_NOT_IMPLEMENTED")
        }
    }

    @Test
    fun `loads a plugin whose registrar cannot report its id and reports the compiler error`() {
        val untold = plugin(directory, "untold", "app.untold", "", tells = NO_ID)
        DetektTool().use { tool ->
            val reply = tool.analyze(request("untold", UNRESOLVED, compiler(listOf(untold))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(reply.findings).isEmpty()
            assertThat(reply.note).isNull()
            assertThat(reply.doubt).isNull()
            assertThat(reply.reused).isFalse()
        }
    }

    @Test
    fun `uses the option processor's id for a failed plugin when the registrar has none`() {
        val untold = plugin(directory, "untold-known", "app.untold", OTHER_COMPILER, tells = NO_ID, processes = PARCELIZE)
        DetektTool().use { tool ->
            val unimplemented = tool.analyze(request("untold-known", UNIMPLEMENTED, compiler(listOf(untold))))
            val unresolved = tool.analyze(request("untold-known", UNRESOLVED, compiler(listOf(untold))))

            assertThat(unimplemented.errors).isEmpty()
            assertThat(unimplemented.unchecked).containsExactly("compiler errors of the compiler plugin $PARCELIZE")
            assertThat(unresolved.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(unresolved.doubt).isNull()
        }
    }

    @Test
    fun `names a failed plugin by jar when no id is available and keeps all compiler errors`() {
        val untold = plugin(directory, "untold-unknown", "app.untold", OTHER_COMPILER, tells = NO_ID)
        DetektTool().use { tool ->
            val reply = tool.analyze(request("untold-unknown", UNIMPLEMENTED, compiler(listOf(untold))))

            assertThat(reply.errors.map { it.kind }).containsExactly("ABSTRACT_MEMBER_NOT_IMPLEMENTED")
            assertThat(reply.doubt)
                .isEqualTo("the compiler plugin of plugin.jar was not loaded (java.lang.NoSuchMethodError: made for another compiler), $UNKNOWN")
        }
    }

    @Test
    fun `drops a plugin after its first call fails and keeps errors it is not known to cause`() {
        val registers = "storage.registerExtension(FirExtensionRegistrarAdapter.Companion, new Later());"
        val later = plugin(directory, "later", "app.later", registers, FAILS_LATER)
        val failed = "a request failed with the compile task's plugins loaded: java.lang.NoSuchMethodError: made for another compiler"
        DetektTool().use { tool ->
            val first = tool.analyze(request("later", UNRESOLVED, compiler(listOf(later))))
            val second = tool.analyze(request("later", OPENED, compiler(listOf(later))))

            assertThat(first.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(first.findings).isEmpty()
            assertThat(first.doubt).isEqualTo("the compiler plugin app.later was not loaded ($failed), $UNKNOWN")
            assertThat(second.errors.map { it.kind }).containsExactly("FINAL_SUPERTYPE")
            assertThat(second.reused).isTrue()
        }
    }

    @Test
    fun `if Parcelize fails on first use, suppresses only missing implementation errors`() {
        val registers = "storage.registerExtension(FirExtensionRegistrarAdapter.Companion, new Later());"
        val later = plugin(directory, "later-known", PARCELIZE, registers, FAILS_LATER)
        DetektTool().use { tool ->
            val unresolved = tool.analyze(request("later-known", UNRESOLVED, compiler(listOf(later))))
            val unimplemented = tool.analyze(request("later-known", UNIMPLEMENTED, compiler(listOf(later))))

            assertThat(unresolved.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(unresolved.doubt).isNull()
            assertThat(unimplemented.errors).isEmpty()
            assertThat(unimplemented.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(unimplemented.reused).isTrue()
        }
    }

    @Test
    fun `reports a plugin as unloaded if its jar lists only an unsupported registrar`() {
        val former = plugin(directory, "former", "app.former", "", processes = "app.former", service = FORMER_REGISTRAR)
        DetektTool().use { tool ->
            val reply = tool.analyze(request("former", UNRESOLVED, compiler(listOf(former))))
            val clean = tool.analyze(request("former", CLEAN, compiler(listOf(former))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(
                reply.doubt
            ).startsWith("the compiler plugin app.former was not loaded (its jar lists no registrar that the Kotlin compiler ")
            assertThat(reply.doubt).endsWith(" calls), $UNKNOWN")
            assertThat(clean.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(clean.unchecked).containsExactly("compiler errors of the compiler plugin app.former")
        }
    }

    @Test
    fun `reports an unreadable plugin jar as unloaded and keeps all errors`() {
        val unread = Files.writeString(directory.resolve("unread.jar"), "no jar").toString()
        DetektTool().use { tool ->
            val reply = tool.analyze(request("unread jar", UNRESOLVED, compiler(listOf(unread))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(reply.doubt).startsWith("the compiler plugin of unread.jar was not loaded (java.util.zip.ZipException: ")
        }
    }

    @Test
    fun `ignores jars that list no plugin`() {
        DetektTool().use { tool ->
            val reply = tool.analyze(request("library", CLEAN, compiler(listOf(allOpen, jar.toString()))))

            assertThat(reply.note).isNull()
            assertThat(reply.unchecked).isEmpty()
        }
    }

    @Test
    fun `loads a plugin built for the shaded compiler with an unshaded compiler`() {
        val names =
            """
            Class<?> element = org.jetbrains.kotlin.com.intellij.psi.PsiElement.class;
            if (!element.getName().equals("com.intellij.psi.PsiElement")) {
                throw new IllegalStateException(element.getName());
            }
            """
        val bundling = plugin(directory, "bundling", "app.bundling", names)
        DetektTool().use { tool ->
            val reply = tool.analyze(request("bundling", UNRESOLVED, compiler(listOf(bundling))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
        }
    }

    @Test
    fun `setups share a compiler plugin's classes until all are released or its jar is rebuilt`() {
        System.clearProperty(PLUGIN_LOADS)
        val counting = "static { System.setProperty(\"$PLUGIN_LOADS\", String.valueOf(Integer.getInteger(\"$PLUGIN_LOADS\", 0) + 1)); }"
        val counted = Path.of(plugin(directory, "counted", "app.counted", "", extra = counting))
        val loads = { Integer.getInteger(PLUGIN_LOADS, 0) }
        DetektTool().use { tool ->
            listOf("one", "two").forEach { tool.analyze(request(it, CLEAN, compiler(listOf(counted.toString())))) }
            val shared = loads()
            Files.setLastModifiedTime(counted, FileTime.from(Files.getLastModifiedTime(counted).toInstant() + Duration.ofSeconds(2)))
            tool.analyze(request("three", CLEAN, compiler(listOf(counted.toString()))))
            val rebuilt = loads()
            tool.release(listOf("one", "two", "three"))
            tool.analyze(request("one", CLEAN, compiler(listOf(counted.toString()))))

            assertThat(shared).isEqualTo(1)
            assertThat(rebuilt).isEqualTo(2)
            assertThat(loads()).isEqualTo(3)
        }
    }

    @Test
    fun `closing the tool disposes all plugin resources even if one throws`() {
        val marker = directory.resolve("disposed")
        val disposes =
            """
            storage.registerDisposable(() -> { throw new IllegalStateException("cannot be disposed of"); });
            storage.registerDisposable(() -> new java.io.File("$marker").mkdir());
            """
        val disposing = plugin(directory, "disposing", "app.disposing", disposes)
        val during =
            DetektTool().use { tool ->
                tool.analyze(request("disposing", UNRESOLVED, compiler(listOf(disposing)))) to marker.exists()
            }

        assertThat(during.first.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
        assertThat(during.second).isFalse()
        assertThat(marker.exists()).isTrue()
    }

    @Test
    fun `reports a missing registrar as a load failure and keeps all compiler errors`() {
        val unheld = directory.resolve("unheld.jar")
        JarOutputStream(unheld.outputStream()).use { out ->
            out.putNextEntry(JarEntry("META-INF/services/$REGISTRAR"))
            out.write("Absent\n".toByteArray())
            out.closeEntry()
        }
        DetektTool().use { tool ->
            val reply = tool.analyze(request("unheld", UNRESOLVED, compiler(listOf(unheld.toString()))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(reply.doubt)
                .isEqualTo("the compiler plugin of unheld.jar was not loaded (java.lang.ClassNotFoundException: Absent), $UNKNOWN")
        }
    }

    @Test
    fun `skips plugins with missing jars and keeps errors they are not known to cause`() {
        val parcelize = plugin(directory, "parcelize-beside", PARCELIZE, "")
        val gone = directory.resolve("gone.jar").toString()
        DetektTool().use { tool ->
            val reply = tool.analyze(request("gone", UNRESOLVED, compiler(listOf(gone), whole = false)))
            val beside = tool.analyze(request("gone beside", UNIMPLEMENTED, compiler(listOf(gone, parcelize), whole = false)))
            val unread = tool.analyze(request("unread", UNRESOLVED, compiler(emptyList(), whole = false)))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(reply.doubt).isEqualTo("the compiler plugin jar gone.jar was not loaded (it is not there), $UNKNOWN")
            assertThat(beside.errors).isEmpty()
            assertThat(beside.unchecked)
                .containsExactly("compiler errors of the compiler plugin jar gone.jar", "compiler errors of the compiler plugin $PARCELIZE")
            assertThat(unread.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(unread.doubt).startsWith("a compiler plugin of the compile task was not loaded (not every jar of the compile task's")
        }
    }

    @Test
    fun `fails the request if no plugin caused the failure`() {
        val broken = Files.writeString(directory.resolve("baseline.xml"), "not a baseline").toString()
        DetektTool().use { tool ->
            val asked = request("fails", directory, jar, UNRESOLVED, baseline = broken, compiler = compiler(listOf(allOpen)))
            val failed = runCatching { tool.analyze(asked) }

            assertThat(failed.isFailure).isTrue()
            assertThat(tool.analyze(request("fails", UNRESOLVED, compiler(listOf(allOpen)))).errors).hasSize(1)
        }
    }
}
