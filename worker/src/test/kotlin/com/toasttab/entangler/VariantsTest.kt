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
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.tool.CompileError
import com.toasttab.entangler.analyzer.detekt.elsewhere
import com.toasttab.entangler.analyzer.detekt.names
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.writeText

private val TOOLING = Path.of("/cache/ui-tooling-preview.jar")
private val LEAKS = Path.of("/cache/leaks.jar")
private val PACKAGES = mapOf(TOOLING to setOf("androidx.compose.ui.tooling.preview"), LEAKS to setOf("leaks", "leaks.internal"))

private fun named(content: String, vararg entries: Path): Boolean =
    names(content, entries.toList()) { PACKAGES.getValue(it) }

class VariantsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `detects variant-only packages in imports, qualified names and package declarations`() {
        val imported = "package app\n\nimport androidx.compose.ui.tooling.preview.Preview\n\n@Preview\nfun shown() = Unit\n"
        val qualified = "package app\n\nfun watch() = leaks.Watcher.install()\n"
        val beside = "package leaks.internal\n\nclass Helper\n"

        assertThat(named(imported, LEAKS, TOOLING)).isTrue()
        assertThat(named(qualified, LEAKS)).isTrue()
        assertThat(named(beside, LEAKS)).isTrue()
    }

    @Test
    fun `treats both variants alike if the file names no variant-only package`() {
        val plain = "package app\n\nimport androidx.compose.ui.Modifier\n\nfun shown(modifier: Modifier) = modifier\n"

        assertThat(named(plain, TOOLING, LEAKS)).isFalse()
        assertThat(named("package leaksnot\n\nclass A\n", LEAKS)).isFalse()
        assertThat(named(plain)).isFalse()
    }

    @Test
    fun `reports the variant and compiler message even when code generation may still be pending`() {
        val errors =
            listOf(
                CompileError(12, 5, "Unresolved reference 'Preview'.", "UNRESOLVED_REFERENCE"),
                CompileError(3, 28, "Unresolved reference\n    'tooling'.", "UNRESOLVED_REFERENCE"),
            )

        assertThat(elsewhere(errors, "Release"))
            .containsExactly(
                Finding("kotlin", "UNRESOLVED_REFERENCE", "does not compile for release: Unresolved reference 'tooling'.", 3, 28),
                Finding("kotlin", "UNRESOLVED_REFERENCE", "does not compile for release: Unresolved reference 'Preview'.", 12, 5),
            )
            .inOrder()
        assertThat(elsewhere(errors.take(1), "DefaultRelease").single().message).startsWith("does not compile for defaultRelease: ")
    }

    @Test
    fun `lists packages containing classes in jars and class directories`() {
        val disk = Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic, Instant::now)
        val jar = directory.resolve("lib.jar")
        ZipOutputStream(jar.outputStream()).use { zip ->
            listOf("a/b/C.class", "a/b/c/D\$E.class", "a/notes.txt", "META-INF/versions/9/a/x/F.class", "Top.class").forEach {
                zip.putNextEntry(ZipEntry(it))
                zip.closeEntry()
            }
        }
        val classes = directory.resolve("classes")
        listOf("a/b/C.class", "d/E.class", "d/resources/readme.txt").forEach {
            classes.resolve(it).also { file -> file.parent.createDirectories() }.writeText("")
        }

        assertThat(disk.packages(jar)).containsExactly("a.b", "a.b.c")
        assertThat(disk.packages(classes)).containsExactly("a.b", "d")
        assertThat(disk.packages(directory.resolve("absent.jar"))).isEmpty()
    }
}
