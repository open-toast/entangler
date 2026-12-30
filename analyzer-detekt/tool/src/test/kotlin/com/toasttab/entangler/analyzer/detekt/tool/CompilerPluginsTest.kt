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
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private val directory = Files.createTempDirectory("compiler-plugins")
private val jar =
    directory.resolve("lib.jar").also {
        write(it, directory.resolve("work"), "Open" to "public @interface Open {}", "Experimental" to "public class Experimental {}")
    }
private val allOpen = System.getProperty("entangler.compilerPlugin")

private const val OPENED = "package app\n\n@lib.Open\nclass Base\n\nclass Derived : Base()\n\nfun f() {\n}\n"
private const val UNRESOLVED = "package app\n\nfun f() {\n}\n\nfun g(): Int = missing()\n"
private const val UNIMPLEMENTED = "package app\n\ninterface Stored {\n    fun store()\n}\n\nclass Tip : Stored\n\nfun f() {\n}\n"

private const val REGISTRAR = "org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar"

private fun plugin(name: String, id: String, registers: String, extra: String = ""): String {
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
                    public String getPluginId() { return "$id"; }
                    public boolean getSupportsK2() { return true; }
                    public void registerExtensions(ExtensionStorage storage, CompilerConfiguration configuration) {
                        $registers
                    }
                    $extra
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
    val sources = arrayOf(source.toString(), bundled.toString())
    val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", classpath, "-d", output.toString(), *sources)
    check(exit == 0) { "javac failed" }
    val made = work.resolve("plugin.jar")
    JarOutputStream(made.outputStream()).use { out ->
        Files.list(output).use { listed -> listed.filter { it.isRegularFile() }.toList() }.forEach { compiled ->
            out.putNextEntry(JarEntry(compiled.fileName.toString()))
            out.write(compiled.readBytes())
            out.closeEntry()
        }
        out.putNextEntry(JarEntry("META-INF/services/$REGISTRAR"))
        out.write("Plugin\n".toByteArray())
        out.closeEntry()
    }
    return made.toString()
}

private const val FAILS_LATER =
    """
    public static class Later extends FirExtensionRegistrar {
        protected void configurePlugin(FirExtensionRegistrar.ExtensionRegistrarContext context) {
            throw new NoSuchMethodError("made for another compiler");
        }
    }
    """

private fun compiler(plugins: List<String>, options: List<String> = emptyList(), whole: Boolean = true, arguments: List<String> = emptyList()) =
    DetektCompiler(null, null, arguments, plugins, options, whole)

private fun request(setup: String, content: String, compiler: DetektCompiler) =
    request(setup, directory, jar, content, compiler = compiler)

class CompilerPluginsTest {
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
    fun `runs rules but ignores errors a plugin that failed to load could explain`() {
        val broken = plugin("broken", "app.broken", "throw new NoSuchMethodError(\"made for another compiler\");")
        DetektTool().use { tool ->
            val reply = tool.analyze(request("broken", UNRESOLVED, compiler(listOf(broken))))
            val later = tool.analyze(request("broken", UNRESOLVED, compiler(listOf(broken))))

            assertThat(reply.errors).isEmpty()
            assertThat(reply.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(later.reused).isTrue()
        }
    }

    @Test
    fun `a missing Parcelize plugin explains only unimplemented members`() {
        val parcelize = plugin("parcelize", "org.jetbrains.kotlin.parcelize", "throw new NoSuchMethodError(\"made for another compiler\");")
        DetektTool().use { tool ->
            val unimplemented = tool.analyze(request("parcelize", UNIMPLEMENTED, compiler(listOf(parcelize))))
            val unresolved = tool.analyze(request("parcelize", UNRESOLVED, compiler(listOf(parcelize))))
            val plain = tool.analyze(request("plain", UNIMPLEMENTED, DetektCompiler.PLAIN))

            assertThat(unimplemented.errors).isEmpty()
            assertThat(unimplemented.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(unresolved.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
            assertThat(plain.errors.map { it.kind }).containsExactly("ABSTRACT_MEMBER_NOT_IMPLEMENTED")
        }
    }

    @Test
    fun `skips a plugin after its first call fails and suppresses all compiler errors`() {
        val later =
            plugin("later", "app.later", "storage.registerExtension(FirExtensionRegistrarAdapter.Companion, new Later());", FAILS_LATER)
        DetektTool().use { tool ->
            val first = tool.analyze(request("later", UNRESOLVED, compiler(listOf(later))))
            val second = tool.analyze(request("later", OPENED, compiler(listOf(later))))

            assertThat(first.errors).isEmpty()
            assertThat(first.findings.map { it.rule }).contains("EmptyFunctionBlock")
            assertThat(second.errors).isEmpty()
            assertThat(second.reused).isTrue()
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
        val bundling = plugin("bundling", "app.bundling", names)
        DetektTool().use { tool ->
            val reply = tool.analyze(request("bundling", UNRESOLVED, compiler(listOf(bundling))))

            assertThat(reply.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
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
        val disposing = plugin("disposing", "app.disposing", disposes)
        val during =
            DetektTool().use { tool ->
                tool.analyze(request("disposing", UNRESOLVED, compiler(listOf(disposing)))) to marker.exists()
            }

        assertThat(during.first.errors.map { it.kind }).containsExactly("UNRESOLVED_REFERENCE")
        assertThat(during.second).isFalse()
        assertThat(marker.exists()).isTrue()
    }

    @Test
    fun `skips the plugin and suppresses compiler errors if its jar lacks the declared registrar`() {
        val unheld = directory.resolve("unheld.jar")
        JarOutputStream(unheld.outputStream()).use { out ->
            out.putNextEntry(JarEntry("META-INF/services/$REGISTRAR"))
            out.write("Absent\n".toByteArray())
            out.closeEntry()
        }
        DetektTool().use { tool ->
            val reply = tool.analyze(request("unheld", UNRESOLVED, compiler(listOf(unheld.toString()))))

            assertThat(reply.errors).isEmpty()
            assertThat(reply.findings.map { it.rule }).contains("EmptyFunctionBlock")
        }
    }

    @Test
    fun `skips plugins with missing jars and suppresses all compiler errors`() {
        DetektTool().use { tool ->
            val reply = tool.analyze(request("gone", UNRESOLVED, compiler(listOf(directory.resolve("gone.jar").toString()), whole = false)))

            assertThat(reply.errors).isEmpty()
            assertThat(reply.findings.map { it.rule }).contains("EmptyFunctionBlock")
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
