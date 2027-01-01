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

import com.toasttab.entangler.workspace.GIT
import com.toasttab.entangler.workspace.Git
import com.toasttab.entangler.workspace.said
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class Updates(
    stamp: String?,
    private val cache: Path,
    private val launcher: Path,
    private val clock: InstantSource,
    private val lookup: () -> String?
) {
    private class Known(
        val latest: String?,
        val checkedAt: Instant
    )

    val installed: String? = stamp?.trim()?.takeIf(COMMIT::matches)

    @Volatile
    private var known = read()
    private val checking = AtomicBoolean()
    private val told = ConcurrentHashMap.newKeySet<String>()

    fun refresh() {
        if (installed == null || Duration.between(known.checkedAt, clock.instant()) < REFRESH || !checking.compareAndSet(false, true)) {
            return
        }
        try {
            val latest = runCatching(lookup).getOrNull()?.trim()?.takeIf(COMMIT::matches) ?: known.latest
            if (latest != known.latest) {
                told.clear()
            }
            known = Known(latest, clock.instant())
            write()
        } finally {
            checking.set(false)
        }
    }

    fun difference(): String? {
        val latest = known.latest
        if (installed == null || latest == null || latest == installed) {
            return null
        }
        return "entangler on main (${latest.take(
            SHORT_COMMIT
        )}) differs from this installation (${installed.take(SHORT_COMMIT)}). To update, run: $launcher update"
    }

    fun tell(session: String): String? =
        difference()?.takeIf { told.add(session) }

    private fun read(): Known {
        val saved = cache.takeIf { it.exists() }?.let { runCatching { CACHE.decodeFromString<Checked>(it.readText()) }.getOrNull() }
        if (installed == null || saved?.installed != installed) {
            return Known(null, Instant.EPOCH)
        }
        return Known(saved.latest?.takeIf(COMMIT::matches), Instant.ofEpochMilli(saved.checkedAt))
    }

    private fun write() {
        try {
            cache.parent.createDirectories()
            cache.writeText(CACHE.encodeToString(Checked(installed, known.latest, known.checkedAt.toEpochMilli())) + "\n")
        } catch (_: IOException) {
        }
    }
}

internal fun mainCommit(checkout: Path): String? =
    mainCommit(checkout, GIT)

internal fun mainCommit(checkout: Path, git: Git): String? {
    val ssh = System.getenv("GIT_SSH_COMMAND") ?: sshCommand(checkout, git) ?: return null
    val quiet =
        mapOf(
            "GIT_TERMINAL_PROMPT" to "0",
            "GIT_ASKPASS" to "true",
            "SSH_ASKPASS_REQUIRE" to "never",
            "GIT_SSH_COMMAND" to "$ssh -o BatchMode=yes"
        )
    val said = git.said(checkout, listOf("ls-remote", "origin", "refs/heads/main"), environment = quiet)
    return said?.takeIf { it.exit == 0 }?.output?.toString(Charsets.UTF_8)?.substringBefore('\t')
}

private fun sshCommand(checkout: Path, git: Git): String? {
    val said = git.said(checkout, listOf("config", "--get", "core.sshCommand")) ?: return null
    return when (said.exit) {
        0 -> said.output.toString(Charsets.UTF_8).trim()
        1 -> "ssh"
        else -> null
    }
}

private val COMMIT = Regex("[a-f0-9]{40}")
private val REFRESH = Duration.ofHours(1)

internal const val SHORT_COMMIT = 7

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private class Checked(
    @EncodeDefault val installed: String? = null,
    @EncodeDefault val latest: String? = null,
    @EncodeDefault val checkedAt: Long = 0,
)

private val CACHE =
    Json {
        ignoreUnknownKeys = true
    }
