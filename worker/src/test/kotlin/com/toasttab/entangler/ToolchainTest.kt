package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.Toolchain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

private const val VERSION = "9.9.9"

private const val FETCH_STAND_IN =
    """#!/bin/sh
here=${'$'}(dirname "${'$'}0")
mkdir -p "${'$'}here/var/tools/detekt-$VERSION"
echo first > "${'$'}here/var/tools/detekt-$VERSION/first.jar"
while [ ! -e "${'$'}here/go" ]; do sleep 0.05; done
echo second > "${'$'}here/var/tools/detekt-$VERSION/second.jar"
"""

class ToolchainTest {
    private val home = Home(Files.createTempDirectory("toolchain").toRealPath())
    private val go = home.root.resolve("go")
    private val toolchain = Toolchain(home) {}

    init {
        home.logs.createDirectories()
        home.root.resolve("gradlew").also { it.writeText(FETCH_STAND_IN) }.toFile().setExecutable(true)
    }

    @AfterEach
    fun release() {
        go.writeText("")
    }

    @Test
    fun `makes a tool available only after the download finishes`() {
        val directory = home.tools.resolve("detekt-$VERSION")

        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()
        await { directory.resolve("first.jar").exists() }
        Thread.sleep(FRESH_MILLIS + 100)
        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()

        go.writeText("")

        await { toolchain.tool(Tool.DETEKT, VERSION) != null }
        assertThat(directory.resolve("second.jar").exists()).isTrue()
    }

    private fun await(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!done() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertThat(done()).isTrue()
    }
}
