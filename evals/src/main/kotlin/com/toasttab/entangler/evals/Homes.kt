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

package com.toasttab.entangler.evals

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.refusal
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

internal class Homes(
    machine: Machine
) : ProjectCommand(machine, "homes") {
    private val from by option(help = "The Gradle user home to copy from").default("~/.gradle")

    override fun help(context: Context): String =
        """
        Gives every stream its own Gradle user home, with one read-only copy of the dependency cache shared between them.

        Builds that run side by side out of one Gradle user home take turns on its locks, so five sessions at once mostly wait.
        Each stream's `gradle_home` is created with links to the wrapper distributions, toolchains, init scripts and build-scan
        settings of the home named by --from, and a copy of its `gradle.properties`. The project's `dependency_cache` gets a copy
        of that home's downloaded modules without lock files, which Gradle reads through `GRADLE_RO_DEP_CACHE` as its
        documentation describes for a shared read-only cache. Run it once, while no build is using the home it copies from.
        Delete the directories when the evals are over.
        """.trimIndent()

    override fun run() {
        val project = project()
        val source = real(Path.of(expand(from, machine.home)))
        val cache = project.path(project.settings.need("dependency_cache")).createDirectories()
        val modules =
            source.resolve("caches").listDirectoryEntries().map { it.name }.filter { it.startsWith("modules-") }.maxOrNull()
                ?: throw refusal("$source has no downloaded modules to copy")
        val copying = listOf("rsync", "-a", "--exclude", "*.lock", "--exclude", "gc.properties", source.resolve("caches/$modules").toString())
        val copied = machine.run(copying + cache.toString(), null)
        if (copied.status != 0) {
            throw refusal("could not copy the dependency cache: " + copied.errors.takeLast(ERRORS_KEPT))
        }
        for (home in project.gradleHomes()) {
            home.createDirectories()
            LINKED.filter { source.resolve(it).exists() && !home.resolve(it).exists(LinkOption.NOFOLLOW_LINKS) }.forEach {
                Files.createSymbolicLink(home.resolve(it), source.resolve(it))
            }
            if (source.resolve("gradle.properties").exists()) {
                Files.copy(source.resolve("gradle.properties"), home.resolve("gradle.properties"), StandardCopyOption.REPLACE_EXISTING)
            }
            echo(home)
        }
        echo(cache)
    }
}

private val LINKED = listOf("wrapper", "jdks", "init.d", "develocity")
private const val ERRORS_KEPT = 500
