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

package com.toasttab.entangler.client

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val WHERE = "#!/bin/sh\nprintf 'port 47999\\nlogs %s/logs\\nsocket %s/run/worker.sock\\n' \"$0\" \"$0\"\n"

private fun checkout(directory: Path, launcher: String = WHERE): Path {
    val home = directory.toRealPath().resolve("installation")
    home.resolve("bin").createDirectories().resolve("entangle").also { it.writeText(launcher) }.toFile().setExecutable(true)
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
    fun `uses the launcher's port, socket path and event log location`() {
        val home = checkout(temporary)

        val installation = Installation.at(home)

        assertThat(installation.port).isEqualTo(47999)
        assertThat(installation.socket).isEqualTo(home.resolve("bin/entangle/run/worker.sock"))
        assertThat(installation.events).isEqualTo(home.resolve("bin/entangle/logs/events.jsonl"))
        assertThat(installation.launcher).isEqualTo(home.resolve("bin/entangle"))
    }

    @Test
    fun `rejects an installation if the launcher fails or omits a worker file location`() {
        val silent = checkout(temporary.resolve("silent").createDirectories(), "#!/bin/sh\necho 'commands: status'\n")
        val failing = checkout(temporary.resolve("failing").createDirectories(), "#!/bin/sh\necho 'no netcat' >&2\nexit 1\n")
        val socketless = checkout(temporary.resolve("socketless").createDirectories(), "#!/bin/sh\nprintf 'port 1\\nlogs /l\\nsocket \\n'\n")
        val logless = checkout(temporary.resolve("logless").createDirectories(), "#!/bin/sh\nprintf 'port 1\\nlogs \\nsocket /s\\n'\n")

        val unsaid = assertThrows<IllegalStateException> { Installation.at(silent) }
        val failed = assertThrows<IllegalStateException> { Installation.at(failing) }

        assertThat(unsaid).hasMessageThat().isEqualTo("$silent/bin/entangle does not say where its worker's files are")
        assertThat(failed).hasMessageThat().contains("no netcat")
        assertThrows<IllegalStateException> { Installation.at(socketless) }
        assertThrows<IllegalStateException> { Installation.at(logless) }
    }

    @Test
    fun `finds no installation without a launcher above the path`() {
        assertThrows<IllegalStateException> { Installation.above(temporary) }
    }
}
