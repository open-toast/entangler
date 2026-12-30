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

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.relativeTo
import kotlin.io.path.walk
import kotlin.io.path.writeText

internal class Extension(
    private val site: () -> Site
) : CliktCommand(name = "extension") {
    override fun help(context: Context): String =
        """
        An analyzer the installation does not ship, loaded from its extensions directory with a reader of its own in the
        sync and a tool half in a class loader of its own.

        Copies the sample extension into the installation's extensions directory, stops the worker so that the next command
        starts it with the jars, syncs the to-do app's worktree and holds when:

        - check on a file of the kind the sample covers prints a finding that names the file's project as the sample's
        reader reported it from the sync;

        - it prints the finding of the sample's tool half, which says that it ran in a class loader of its own that does
        not reach the worker's analyzers;

        - it prints that the worker does not reach the tool half's classes;

        - status lists the jars;

        - a session's start names the Gradle task the reader noted as the sample's among those the analyzers stand in for;

        - once the jars are gone and the worktree is synced again, a session's start no longer names that task and check
        prints no finding of the sample's.

        Removes the jars and stops the worker afterwards. Needs an Android SDK. No model is called.
        """.trimIndent()

    override fun run() {
        val status =
            withTodo(site(), telling = true, scratch = listOf(SCRATCH)) { prepared ->
                val worker = prepared.worker
                val extending =
                    Extending(
                        home = prepared.site.installation.home,
                        sample = sampleDirectory(),
                        worktree = prepared.worktree,
                        checks = prepared.checks,
                        launch = { worker.launcher(*it.toTypedArray()) },
                        greeted = { session -> HookSession(worker::ask, session, prepared.worktree).hook("SessionStart").text },
                    )
                extending.run()
            }
        throw ProgramResult(status)
    }
}

private fun sampleDirectory(): Path =
    Path.of(Extension::class.java.protectionDomain.codeSource.location.toURI()).parent.resolveSibling("extension")

internal class Extending(
    home: Path,
    private val sample: Path,
    private val worktree: Path,
    private val checks: Checks,
    private val launch: (List<String>) -> String,
    private val greeted: (String) -> String
) {
    private val extensions = home.resolve("extensions")
    private val files = sample.walk().filter { it.isRegularFile() }.map { it.relativeTo(sample) }.toList()
    private val scratch = worktree.resolve(SCRATCH)

    fun run() {
        try {
            for (file in files) {
                val dropped = extensions.resolve(file.toString())
                dropped.parent.createDirectories()
                Files.copy(sample.resolve(file.toString()), dropped, StandardCopyOption.REPLACE_EXISTING)
            }
            scratch.writeText("anything\n")
            restart()
            val found = launch(listOf("check", scratch.toString()))
            checks.expect(SECTION in found, "check prints a finding that rests on what the extension's reader reported from the sync", found)
            checks.expect(TOOL in found, "and the finding of its tool half, which ran in a class loader that does not reach the worker's", found)
            checks.expect(WORKER in found, "and that the worker does not reach the tool half's classes", found)
            val status = launch(listOf("status"))
            val listed = status.lines().firstOrNull { it.startsWith("extensions ") }.orEmpty()
            checks.expect(jars().isNotEmpty() && jars().all { it in listed }, "status lists the extension's jars", status)
            val with = greeted("extension-with")
            checks.expect(TASK in with, "a session's start names the task the reader noted among those the analyzers stand in for", with)
            remove()
            restart()
            val without = greeted("extension-without")
            checks.expect(
                without.isNotEmpty() && TASK !in without,
                "and no longer names it once the extension is gone and the worktree is synced again",
                without
            )
            val left = launch(listOf("check", scratch.toString()))
            checks.expect(RULE !in left, "when check prints no finding of the extension's either", left)
        } finally {
            remove()
            scratch.deleteIfExists()
            val _ = launch(listOf("stop"))
        }
    }

    private fun jars(): List<String> =
        files.filter { it.nameCount == 1 }.map { it.name }

    private fun restart() {
        val _ = launch(listOf("stop"))
        val _ = launch(listOf("sync", worktree.toString()))
    }

    private fun remove() {
        files.forEach { extensions.resolve(it.toString()).deleteIfExists() }
        files.mapNotNull { it.parent }.distinct().forEach { extensions.resolve(it.toString()).deleteIfExists() }
    }
}

internal const val SCRATCH = "app/note.sample"

private const val RULE = "SampleRule"
private const val SECTION = "1:1 $RULE: a sample finding in :app, whose build has sampleCheck: true"
private const val TOOL = "1:1 SampleTool: the tool half ran for :app, own loader true, reaches the worker's analyzers false"
private const val WORKER = "1:1 SampleWorker: the worker reaches the tool half's classes false"

private const val TASK = "sampleCheck"
