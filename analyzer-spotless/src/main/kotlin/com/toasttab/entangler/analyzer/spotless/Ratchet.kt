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

package com.toasttab.entangler.analyzer.spotless

import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Target
import java.nio.file.Path
import java.time.Duration

internal class Ratchet(
    private val host: Host
) {
    private val bases = host.fresh<Pair<Path, String>, String>()

    fun base(root: Path, ref: String): String? =
        bases
            .get(root to ref) { _ ->
                val named = git(root, "rev-parse", "--verify", "--quiet", "$ref^{commit}")
                named?.let { commit -> git(root, "merge-base", commit, "HEAD") ?: commit }.orEmpty()
            }
            .ifEmpty { null }

    fun differs(root: Path, base: String, target: Target): Boolean {
        val held = git(root, "rev-parse", "--verify", "--quiet", "$base:${target.relPath}")
        if (held == null) {
            return git(root, "ls-files", "--error-unmatch", "--", target.relPath) != null ||
                git(root, "check-ignore", "--", target.relPath) == null
        }
        val command = listOf("git", "-C", root.toString(), "hash-object", "--stdin", "--path", target.relPath)
        val named = host.processes.run(command, root, target.content.toByteArray(), LIMIT)
        return named.exit != 0 || named.output.toString(Charsets.UTF_8).trim() != held
    }

    private fun git(root: Path, vararg arguments: String): String? =
        host.processes.git(root, arguments.toList())?.trim()?.ifEmpty { null }
}

private val LIMIT = Duration.ofSeconds(10)
