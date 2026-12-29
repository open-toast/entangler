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

import com.toasttab.entangler.client.deleteTree
import com.toasttab.entangler.client.run
import com.toasttab.entangler.harness.Setup
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.isExecutable
import kotlin.io.path.writeText

internal const val PI_SHELL = "bash"

internal const val PI_MODEL = "anthropic/scripted"

/**
 * When [home] is inside the installation, a symlink from [home] to the installation creates a directory cycle. Use a wrapper
 * for [launcher] instead.
 */
internal fun scriptedPiHome(home: Path, setup: Setup, launcher: Path, origin: String) {
    deleteTree(home)
    val agent = home.resolve(setup.directory)
    val extension = agent.resolve(setup.file)
    extension.parent.createDirectories()
    extension.writeText(setup.content.orEmpty())
    agent.resolve("models.json").writeText(scriptedPiModels(origin))
    reach(home, launcher)
}

internal fun scriptedPiSession(home: Path, setup: Setup, launcher: Path, origin: String, theirs: Map<String, String>): Map<String, String> {
    scriptedPiHome(home, setup, launcher, origin)
    return scriptedPiEnvironment(theirs, home)
}

internal fun scriptedPiModels(origin: String): String {
    val model = PiModel(PI_MODEL.substringAfter('/'), listOf("input", "output", "cacheRead", "cacheWrite").associateWith { 0 })
    val models = PiModels(mapOf(PI_MODEL.substringBefore('/') to PiProvider(origin, "dummy", listOf(model))))
    return Json.encodeToString(PiModels.serializer(), models)
}

@Serializable
private class PiModels(
    val providers: Map<String, PiProvider>
)

@Serializable
private class PiProvider(
    val baseUrl: String,
    val apiKey: String,
    val models: List<PiModel>,
)

@Serializable
private class PiModel(
    val id: String,
    val cost: Map<String, Int>
)

internal fun scriptedPiEnvironment(theirs: Map<String, String>, home: Path): Map<String, String> =
    theirs - PI_OWN + mapOf("HOME" to home.toString(), "PI_OFFLINE" to "1")

/**
 * Lists missing prerequisites for a scripted pi session, excluding the Android SDK. Checks for pi on the PATH in
 * [environment], calls [runs] to verify that pi can start with the installed Node version, and checks that [llmposter]
 * is executable.
 */
fun lackingScriptedPi(environment: Map<String, String>, llmposter: Path?, runs: (Path) -> Boolean = ::runs): List<String> {
    val found = onPath(environment, PI)
    return listOfNotNull(
        when {
            found == null -> "no $PI on the PATH: install pi"
            !runs(found) -> "$found --version fails: pi needs a newer Node on the PATH"
            else -> null
        },
        if (llmposter?.isExecutable() == true) null else "no llmposter executable for this machine at $llmposter"
    )
}

private fun runs(pi: Path): Boolean =
    try {
        run(listOf(pi.toString(), "--version"), limit = ANSWERS).status == 0
    } catch (_: IOException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

private const val PI = "pi"
private val PI_OWN =
    setOf("ANTHROPIC_API_KEY", "ANTHROPIC_OAUTH_TOKEN", "ANTHROPIC_AUTH_TOKEN", "PI_CODING_AGENT_DIR", "PI_CODING_AGENT_SESSION_DIR")
private val ANSWERS = Duration.ofSeconds(30)
