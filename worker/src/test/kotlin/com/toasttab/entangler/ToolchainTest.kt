package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.Toolchain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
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

private const val FAILING_STAND_IN =
    """#!/bin/sh
echo "asked for ${'$'}@"
exit 1
"""

class ToolchainTest {
    private val home = Home(Files.createTempDirectory("toolchain").toRealPath())
    private val go = home.root.resolve("go")
    private val said = CopyOnWriteArrayList<String>()
    private val toolchain = Toolchain(home) { said += it }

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
        Thread.sleep(FRESH + Duration.ofMillis(100))
        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()

        go.writeText("")

        await { toolchain.tool(Tool.DETEKT, VERSION) != null }
        assertThat(directory.resolve("second.jar").exists()).isTrue()
    }

    @Test
    fun `delays retries if a tool is still missing and appends each fetch to the log`() {
        home.root.resolve("gradlew").writeText(FAILING_STAND_IN)

        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()
        await { "fetch detekt $VERSION exit=1" in said }
        Thread.sleep(FRESH + Duration.ofMillis(100))
        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()
        assertThat(toolchain.tool(Tool.ANDROID_LINT, VERSION)).isNull()
        await { "fetch android-lint $VERSION exit=1" in said }

        assertThat(
            said.filter {
                it.startsWith("fetching")
            }
        ).containsExactly("fetching detekt $VERSION", "fetching android-lint $VERSION").inOrder()
        assertThat(home.logs.resolve("fetch.log").readLines())
            .containsExactly("asked for -q :tools:fetch -Pdetekt.version=$VERSION", "asked for -q :tools:fetch -Pandroid-lint.version=$VERSION")
            .inOrder()
    }
}
