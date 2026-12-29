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

import com.toasttab.entangler.client.androidSdk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.readText

/**
 * Returns one sentence per missing regression prerequisite for the given [environment] and user [home], or an empty list if
 * none are missing. All commands require an Android SDK. The scripted agent session also requires Claude Code with entangler's
 * hooks installed and the [llmposter] executable.
 */
fun lacking(environment: Map<String, String>, home: String, llmposter: Path?): List<String> =
    listOfNotNull(lackingSdk(environment, home)) + lackingScripted(environment, home, llmposter)

/** Returns a message if the Android SDK required by every regression command is missing, or null if it is available. */
fun lackingSdk(environment: Map<String, String>, home: String): String? {
    val sdk = androidSdk(environment, home)
    return if (Path.of(sdk).isDirectory()) null else "no Android SDK at $sdk: set ANDROID_HOME to one"
}

/** Lists missing prerequisites for the scripted agent session, excluding the Android SDK. */
@Suppress("NoRawJson")
fun lackingScripted(environment: Map<String, String>, home: String, llmposter: Path?): List<String> {
    val found = environment["PATH"].orEmpty().split(':').filter { it.isNotEmpty() }.any { Path.of(it).resolve(CLAUDE).isExecutable() }
    val installed = installedSettings(environment, home)
    val hooks =
        installed
            .takeIf { it.exists() }
            ?.let { runCatching { Json.parseToJsonElement(it.readText()) as? JsonObject }.getOrNull() }
            ?.let { scriptedSettings(it, Path.of(CLAUDE), 0) }
    return listOfNotNull(
        if (found) null else "no $CLAUDE on the PATH: install Claude Code",
        if (hooks != null) null else "$installed has no entangler hooks: run bin/entangle install claude",
        if (llmposter?.isExecutable() == true) null else "no llmposter executable for this machine at $llmposter"
    )
}

private const val CLAUDE = "claude"
