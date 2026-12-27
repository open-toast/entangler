package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private fun checkout(directory: Path): Path {
    val home = directory.toRealPath().resolve("installation")
    home.resolve("bin").createDirectories().resolve("entangle").also { it.writeText("#!/bin/sh\n") }.toFile().setExecutable(true)
    return home
}

class InstallationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `finds the nearest ancestor directory with a launcher`() {
        val home = checkout(temporary)
        val classes = home.resolve("regression/build/classes/kotlin/main").createDirectories()

        assertThat(Installation.above(classes).home).isEqualTo(home)
        assertThat(Installation.above(home).home).isEqualTo(home)
        assertThat(Installation.above(home.resolve("regression/build/install/regression/lib/regression.jar")).home).isEqualTo(home)
    }

    @Test
    fun `identifies an installation by its real path`() {
        val home = checkout(temporary)
        val link = Files.createSymbolicLink(home.resolveSibling("${home.fileName}-link"), home)

        assertThat(Installation.above(link.resolve("regression")).home).isEqualTo(home)
    }

    @Test
    fun `finds no installation without a launcher above the path`() {
        assertThrows<IllegalStateException> { Installation.above(temporary) }
    }
}
