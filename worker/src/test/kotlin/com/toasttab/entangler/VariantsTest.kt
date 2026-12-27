package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.protocol.CompileError
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.current
import com.toasttab.entangler.engine.elsewhere
import com.toasttab.entangler.engine.names
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.writeText

private val TOOLING = Path.of("/cache/ui-tooling-preview.jar")
private val LEAKS = Path.of("/cache/leaks.jar")
private val PACKAGES = mapOf(TOOLING to setOf("androidx.compose.ui.tooling.preview"), LEAKS to setOf("leaks", "leaks.internal"))
private const val MINUTE = 60_000L
private const val WRITTEN = 100 * MINUTE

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

        assertThat(elsewhere(errors, "Release")).containsExactly(
            Finding("kotlin", "UNRESOLVED_REFERENCE", "does not compile for release: Unresolved reference 'tooling'.", 3, 28),
            Finding("kotlin", "UNRESOLVED_REFERENCE", "does not compile for release: Unresolved reference 'Preview'.", 12, 5),
        ).inOrder()
        assertThat(elsewhere(errors.take(1), "DefaultRelease").single().message).startsWith("does not compile for defaultRelease: ")
    }

    @Test
    fun `uses a lint model no older than the build script and at most 20 minutes older than the usual model`() {
        val sameBuild = Duration.ofMinutes(20).toMillis()

        assertThat(current(WRITTEN, usual = WRITTEN + MINUTE, script = WRITTEN - MINUTE)).isTrue()
        assertThat(current(WRITTEN, usual = WRITTEN - 60 * MINUTE, script = WRITTEN)).isTrue()
        assertThat(current(WRITTEN, usual = WRITTEN + sameBuild, script = 0)).isTrue()
        assertThat(current(WRITTEN, usual = WRITTEN + sameBuild + 1, script = 0)).isFalse()
        assertThat(current(WRITTEN, usual = WRITTEN, script = WRITTEN + 1)).isFalse()
    }

    @Test
    fun `lists packages containing classes in jars and class directories`() {
        val disk = Disk(Duration.ZERO, UNUSED, ::monotonic)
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
