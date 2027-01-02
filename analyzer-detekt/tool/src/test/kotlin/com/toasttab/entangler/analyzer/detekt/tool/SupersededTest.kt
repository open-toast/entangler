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
import com.intellij.openapi.module.Module
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.EverythingGlobalScope
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.LightVirtualFile
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.telling
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.time.InstantSource
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private class Library(
    val searched: GlobalSearchScope
)

private class Placed(
    private val at: String
) : LightVirtualFile(at.substringAfterLast('/')) {
    override fun getPath(): String =
        at
}

class SupersededTest(
    @param:TempDir private val temporary: Path
) {
    private val classes = temporary.resolve("superseded").createDirectories()
    private val library = Library(EverythingGlobalScope())
    private val superseded = Superseded(listOf(library), listOf(classes.toString(), "$classes/absent.jar"))
    private val facades = Facades()

    private fun seen(file: String): Boolean =
        library.searched.contains(Placed("$classes/$file"))

    private fun compiled(file: String): VirtualFile {
        classes.resolve(file).also { it.parent.createDirectories() }.writeText("")
        return Placed("$classes/$file")
    }

    @Test
    fun `hides a file's top-level class by package and default or explicit JVM name`() {
        val sources =
            listOf(
                DetektSource("src/app/Steps.kt", "package app.deep\n\nfun steps() = 1\n"),
                DetektSource("src/app/named.kt", "@file:JvmName(\"Others\")\n\npackage `app`.deep\n"),
                DetektSource("src/Bare.kt", "fun bare() = 2\n"),
                DetektSource("src/app/Part.kt", "@file:JvmName(\"Whole\")\n@file:JvmMultifileClass\n\npackage app.deep\n"),
            )

        val taken = superseded.read(facades.of(sources), emptySet())

        val files = listOf("app/deep/StepsKt.class", "app/deep/Others.class", "BareKt.class", "app/deep/Whole.class", "app/deep/NamedKt.class")
        assertThat(taken).isTrue()
        assertThat(files.filter(::seen)).containsExactly("app/deep/Whole.class", "app/deep/NamedKt.class")
    }

    @Test
    fun `keeps other packages, unrelated classes, sources, jar entries and files outside class directories`() {
        superseded.read(facades.of(listOf(DetektSource("src/app/Steps.kt", "package app\n"))), emptySet())

        val files = listOf("lib/StepsKt.class", "app/Steps.class", "app/StepsKt.kt", "bundled.jar!/app/StepsKt.class", "app/StepsKt\$1.class")
        assertThat(files.filter(::seen)).containsExactlyElementsIn(files)
        assertThat(library.searched.contains(Placed("/elsewhere/app/StepsKt.class"))).isTrue()
        assertThat(seen("app/StepsKt.class")).isFalse()
    }

    @Test
    fun `rebuilds after reading sources only if an existing compiled copy would become hidden or visible`() {
        compiled("app/StepsKt.class")
        val steps = DetektSource("src/app/Steps.kt", "package app\n")
        val added = DetektSource("src/app/Added.kt", "package app\n")
        val first = superseded.read(facades.of(listOf(added)), emptySet())

        val hiding = superseded.read(facades.of(listOf(added, steps)), emptySet())
        val kept = seen("app/StepsKt.class")
        val fresh = Superseded(listOf(library), listOf(classes.toString()))
        val all = fresh.read(facades.of(listOf(added, steps)), emptySet())
        val fewer = fresh.read(facades.of(listOf(steps)), emptySet())
        val showing = fresh.read(facades.of(emptyList()), emptySet())

        assertThat(listOf(first, hiding, kept, all, fewer, showing)).containsExactly(true, false, true, true, true, false).inOrder()
    }

    @Test
    fun `hides all copies of a class and its nested classes and rebuilds if the set to hide changes`() {
        val taken = superseded.read(facades.of(emptyList()), setOf("app/StepsKt"))

        val hidden = listOf("app/StepsKt.class", "absent.jar!/app/StepsKt.class", "app/StepsKt\$1.class")
        val shown = listOf("app/Steps.class", "lib/StepsKt.class", "absent.jar!/app/Steps.class", "app/StepsKt.kt")
        assertThat(taken).isTrue()
        assertThat(hidden.filter(::seen)).isEmpty()
        assertThat(shown.filter(::seen)).containsExactlyElementsIn(shown)
        assertThat(library.searched.contains(Placed("/elsewhere/app/StepsKt.class"))).isTrue()
        assertThat(superseded.read(facades.of(emptyList()), setOf("app/StepsKt"))).isTrue()
        assertThat(superseded.read(facades.of(emptyList()), emptySet())).isFalse()
        assertThat(superseded.read(facades.of(emptyList()), setOf("app/StepsKt", "app/Other"))).isFalse()
    }

    @Test
    fun `preserves library search scope answers for queries other than file lookups`() {
        val module = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Module::class.java)) { _, _, _ -> null } as Module

        assertThat(library.searched.isSearchInLibraries).isTrue()
        assertThat(library.searched.isSearchInModuleContent(module)).isTrue()
        assertThat(library.searched).isNotInstanceOf(EverythingGlobalScope::class.java)
    }

    @Test
    fun `each reply explains skipped checks only if the compiler can't tell which declaration won`() {
        val base = temporary.resolve("untelling").createDirectories()
        val jar = base.resolve("lib.jar").also { write(it, base.resolve("work"), "Open" to "public @interface Open {}") }
        val source = "package app\n\nfun f(): Int = 1\n"

        val replies =
            listOf(false, true).map { telling ->
                DetektTool(InstantSource.system(), Leftovers.KNOWN, printing(), telling, {}, ::Superseded).use {
                    it.analyze(request("telling $telling", base, jar, source))
                }
            }

        val rule = "findings that depend on a call resolving to a file its detekt task reads and not to the file's compiled copy"
        assertThat(replies.map { it.unchecked }).containsExactly(listOf(rule), emptyList<String>()).inOrder()
        assertThat(replies.map { it.note == null }).containsExactly(false, true).inOrder()
        assertThat(telling()).isTrue()
    }

    @Test
    fun `each reply explains skipped checks only if the library search scope is inaccessible`() {
        val base = temporary.resolve("unhidden").createDirectories()
        val jar = base.resolve("lib.jar").also { write(it, base.resolve("work"), "Open" to "public @interface Open {}") }
        val source = "package app\n\nfun f(): Int = 1\n"
        val unseeing = { _: List<Any>, classpath: List<String> -> Superseded(listOf(Any()), classpath) }
        val blind = DetektTool(InstantSource.system(), Leftovers.KNOWN, printing(), telling(), {}, unseeing)

        val unhidden = blind.use { tool -> List(2) { tool.analyze(request("blind", base, jar, source)) } }
        val hidden = DetektTool().use { it.analyze(request("seeing", base, jar, source)) }

        val rule = "findings that depend on a call resolving to a file its detekt task reads and not to the file's compiled copy"
        val why =
            "the Kotlin compiler ${KotlinCompilerVersion.VERSION} keeps what its libraries are searched through in a way that is " +
                "not known here"
        assertThat(unhidden.map { it.unchecked }).containsExactly(listOf(rule), listOf(rule))
        assertThat(unhidden.map { it.note }).containsExactly(why, why)
        assertThat(hidden.unchecked).isEmpty()
        assertThat(hidden.note).isNull()
    }

    @Test
    fun `a setup without libraries is not blind`() {
        assertThat(Superseded(emptyList(), emptyList()).blind).isFalse()
        assertThat(Superseded(listOf(Any()), emptyList()).blind).isTrue()
        assertThat(superseded.blind).isFalse()
    }

    @Test
    fun `warns once that nothing is hidden when the library search scope cannot be found`() {
        val said = ByteArrayOutputStream()
        val usual = System.err
        System.clearProperty("entangler.superseded.told.${KotlinCompilerVersion.VERSION}")
        System.setErr(PrintStream(said))
        try {
            Superseded(listOf(Any()), emptyList())
            Superseded(listOf(Any()), emptyList())
        } finally {
            System.setErr(usual)
        }

        assertThat(said.toString().lines().filter { it.isNotEmpty() }).hasSize(1)
        assertThat(said.toString()).contains("so a call can resolve to the compiled copy of a function a source file declares")
    }
}
