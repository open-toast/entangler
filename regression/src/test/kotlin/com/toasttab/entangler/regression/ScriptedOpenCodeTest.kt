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

package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.run
import com.toasttab.entangler.harness.opencode.OpenCode
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val MODEL_ORIGIN = "http://127.0.0.1:4000"
private val QUIET =
    mapOf("OPENCODE_DISABLE_AUTOUPDATE" to "1", "OPENCODE_DISABLE_FREE_MODELS" to "1", "OPENCODE_DISABLE_MODELS_FETCH" to "1")

class ScriptedOpenCodeTest {
    @TempDir
    lateinit var temporary: Path

    private fun executable(name: String, script: String): Path {
        val file = temporary.resolve("bin-$name").createDirectories().resolve(name)
        file.writeText(script)
        file.toFile().setExecutable(true)
        return file
    }

    @Test
    fun `scripted OpenCode home includes this build's plugin in the plugin directory and the model address`() {
        val home = temporary.resolve("home")
        home.resolve(".config/opencode/plugins").createDirectories().resolve("theirs.ts").writeText("export default {};\n")

        scriptedOpenCodeHome(home, OpenCode().setup, Path.of("/opt/entangler/bin/entangle"), MODEL_ORIGIN)

        assertThat(home.resolve(".config/opencode/plugins/entangler.ts").readText()).isEqualTo(OpenCode().setup.content)
        assertThat(home.resolve(".config/opencode/plugins/theirs.ts").exists()).isFalse()
        assertThat(home.resolve(".config/opencode/opencode.json").readText())
            .isEqualTo(
                """{"providers":{"scripted":{"name":"scripted","package":"@ai-sdk/anthropic","settings":""" +
                    """{"baseURL":"$MODEL_ORIGIN/v1","apiKey":"dummy"},"models":{"scripted":{}}}},"model":"scripted/scripted"}"""
            )
    }

    @Test
    fun `scripted OpenCode launcher forwards arguments to the installed launcher`() {
        val home = temporary.resolve("home")
        val launcher = executable("entangle", "#!/bin/sh\necho \"$0: $*\"\n")

        scriptedOpenCodeHome(home, OpenCode().setup, launcher, MODEL_ORIGIN)

        val ran = run(listOf(home.resolve(".entangler/bin/entangle").toString(), "hook", "opencode"))
        assertThat(ran.output).isEqualTo("$launcher: hook opencode\n")
    }

    @Test
    fun `scripted OpenCode uses its own home with no inherited credentials or downloads`() {
        val theirs =
            mapOf(
                "PATH" to "/usr/bin",
                "HOME" to "/home/dev",
                "ANTHROPIC_API_KEY" to "theirs",
                "ANTHROPIC_AUTH_TOKEN" to "theirs",
                "ANTHROPIC_BASE_URL" to "https://elsewhere",
                "OPENCODE_API_KEY" to "theirs",
                "OPENCODE_CONFIG" to "/elsewhere/opencode.json",
                "OPENCODE_CONFIG_CONTENT" to "{}",
                "OPENCODE_CONFIG_DIR" to "/elsewhere",
                "XDG_CACHE_HOME" to "/elsewhere/cache",
                "XDG_CONFIG_HOME" to "/elsewhere/config",
                "XDG_DATA_HOME" to "/elsewhere/data",
                "XDG_STATE_HOME" to "/elsewhere/state",
            )

        assertThat(scriptedOpenCodeEnvironment(theirs, Path.of("/var/home")))
            .isEqualTo(mapOf("PATH" to "/usr/bin", "HOME" to "/var/home") + QUIET)
    }

    @Test
    fun `creates the scripted OpenCode home before setting up the environment`() {
        val home = temporary.resolve("home")
        val launcher = Path.of("/opt/entangler/bin/entangle")

        val environment = scriptedOpenCodeSession(home, OpenCode().setup, launcher, MODEL_ORIGIN, mapOf("PATH" to "/usr/bin"))

        assertThat(environment).isEqualTo(mapOf("PATH" to "/usr/bin", "HOME" to home.toString()) + QUIET)
        assertThat(home.resolve(".config/opencode/plugins/entangler.ts").exists()).isTrue()
    }

    @Test
    fun `reports no missing dependencies when OpenCode and llmposter are available`() {
        val openCode = executable("opencode", "#!/bin/sh\nexit 1\n")
        val llmposter = executable("llmposter", "")

        assertThat(lackingScriptedOpenCode(mapOf("PATH" to "/nowhere::${openCode.parent}"), llmposter)).isEmpty()
    }

    @Test
    fun `reports missing OpenCode or llmposter`() {
        val openCode = executable("opencode", "")
        val llmposter = executable("llmposter", "")
        val unusable = temporary.resolve("bin-unusable").createDirectories().resolve("opencode").also { it.writeText("") }

        assertThat(lackingScriptedOpenCode(mapOf("PATH" to "/nowhere"), llmposter)).containsExactly("no opencode on the PATH: install OpenCode")
        assertThat(lackingScriptedOpenCode(emptyMap(), llmposter)).containsExactly("no opencode on the PATH: install OpenCode")
        assertThat(lackingScriptedOpenCode(mapOf("PATH" to unusable.parent.toString()), llmposter))
            .containsExactly("no opencode on the PATH: install OpenCode")
        assertThat(lackingScriptedOpenCode(mapOf("PATH" to openCode.parent.toString()), null))
            .containsExactly("no llmposter executable for this machine at null")
        assertThat(lackingScriptedOpenCode(mapOf("PATH" to openCode.parent.toString()), unusable))
            .containsExactly("no llmposter executable for this machine at $unusable")
    }
}
