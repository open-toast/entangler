package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.Toolchain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.writeText

private const val VERSION = "9.9.9"

private val HEARD_WITHIN = Duration.ofMinutes(2)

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
    private val said = LinkedBlockingQueue<String>()
    private val heard = mutableListOf<String>()
    private val toolchain = Toolchain(home, Duration.ZERO) { said += it }

    init {
        home.logs.createDirectories()
        home.root.resolve("gradlew").also { it.writeText(FETCH_STAND_IN) }.toFile().setExecutable(true)
    }

    @AfterEach
    fun release() {
        go.writeText("")
    }

    private fun hear(line: String) {
        while (line !in heard) {
            heard += checkNotNull(said.poll(HEARD_WITHIN.toMinutes(), TimeUnit.MINUTES)) { "the toolchain never said: $line" }
        }
    }

    @Test
    fun `makes a tool available only after the download finishes`() {
        val directory = home.tools.resolve("detekt-$VERSION")

        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()
        await { directory.resolve("first.jar").exists() }
        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()

        go.writeText("")
        hear("fetch detekt $VERSION exit=0")

        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isEqualTo(directory)
        assertThat(directory.resolve("second.jar").exists()).isTrue()
    }

    @Test
    fun `delays retries if a tool is still missing and appends each fetch to the log`() {
        home.root.resolve("gradlew").writeText(FAILING_STAND_IN)

        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()
        hear("fetch detekt $VERSION exit=1")
        assertThat(toolchain.tool(Tool.DETEKT, VERSION)).isNull()
        assertThat(toolchain.tool(Tool.ANDROID_LINT, VERSION)).isNull()
        hear("fetch android-lint $VERSION exit=1")

        assertThat(heard.filter { it.startsWith("fetching") })
            .containsExactly("fetching detekt $VERSION", "fetching android-lint $VERSION")
            .inOrder()
        assertThat(home.logs.resolve("fetch.log").readLines())
            .containsExactly("asked for -q :tools:fetch -Pdetekt.version=$VERSION", "asked for -q :tools:fetch -Pandroid-lint.version=$VERSION")
            .inOrder()
    }
}
