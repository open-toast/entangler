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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.fixed
import com.toasttab.entangler.client.tableLines
import com.toasttab.entangler.client.tableRow
import java.time.Duration

internal class Git(
    private val client: Client
) : CliktCommand(name = "git") {
    private val worktree by argument(help = "The worktree to run git in")
    private val rounds by option(help = "Runs of each command").int().default(7)
    private val pauseMs by option(help = "The pause before each run").int().default(500)

    override fun help(context: Context): String =
        """
        Times the git commands the worker runs in a worktree, to show what the repository's own state costs each hook.

        Each run follows a pause, as a hook follows an agent's last one. Nothing is written: git runs with --no-optional-locks, as
        the worker runs it. A few unmeasured runs come first, so that the times are not those of this program starting up.
        """.trimIndent()

    override fun run() {
        val tracked = git("ls-files", "-z").output.split("\u0000")
        val batch = tracked.take(BATCH_FROM).filterIndexed { index, name -> index % BATCH_EVERY == 0 && name.isNotEmpty() }
        val upstream = git("symbolic-ref", "--quiet", "refs/remotes/origin/HEAD").output.trim()
        val base = git("merge-base", "HEAD", upstream).output.trim()
        repeat(WARM_UP) { git("--version") }
        tableLines(listOf("Command", "Median ms", "Fastest ms", "Slowest ms"), emptyList()).forEach { echo(it) }
        for (command in commands(upstream, base, batch.joinToString("") { "HEAD:$it\n" })) {
            val samples =
                List(rounds) {
                    client.time.pause(Duration.ofMillis(pauseMs.toLong()))
                    client.time.timed { git(*command.words.toTypedArray(), input = command.input) }.first
                }
            echo(gitRow(command.label, samples))
        }
    }

    private fun git(vararg words: String, input: String = ""): Ran =
        client.run(listOf("git", "-C", worktree, "--no-optional-locks", *words), input = input)
}

internal data class GitCommand(
    val label: String,
    val words: List<String>,
    val input: String = "",
)

internal fun commands(upstream: String, base: String, batch: String): List<GitCommand> =
    listOf(
        GitCommand("version, which is what starting git costs", listOf("--version")),
        GitCommand("the commit, on first sight of a checkout", listOf("rev-parse", "--verify", "--quiet", "HEAD")),
        GitCommand(
            "status, after a shell command and at a stop",
            listOf("status", "--porcelain=v2", "--branch", "--no-renames", "--untracked-files=normal", "-z"),
        ),
        GitCommand("what 20 files held at the commit, for the files a shell command changed", listOf("cat-file", "--batch"), batch),
        GitCommand(
            "where HEAD has been, after a commit made in the checkout",
            listOf("reflog", "show", "-n", "40", "--format=%H %gs", "HEAD"),
        ),
        GitCommand(
            "where the branch left the default branch, when a command asks Gradle for analyzer tasks",
            listOf("merge-base", "HEAD", upstream),
        ),
        GitCommand(
            "what the branch changes, for the same",
            listOf("diff", "--name-only", "--no-renames", "--diff-filter=d", "-z", base, "HEAD"),
        ),
        GitCommand("the builds of the worktree, once a minute", listOf("ls-files", "--") + SETTINGS),
        GitCommand(
            "the root build's logic files, once a minute",
            listOf("ls-files", "--cached", "--others", "--exclude-standard", "-z", "--") + LOGIC,
        ),
    )

internal fun gitRow(label: String, samples: List<Double>): String =
    tableRow(listOf(label, median(samples).fixed(0), samples.min().fixed(0), samples.max().fixed(0)))

private val LOGIC = listOf("build.gradle", "build.gradle.kts", "gradle.properties", "gradle/*.gradle", "gradle/*.gradle.kts", "buildSrc")
private val SETTINGS = listOf("settings.gradle", "settings.gradle.kts", "*/settings.gradle", "*/settings.gradle.kts")
private const val WARM_UP = 10
private const val BATCH_FROM = 200
private const val BATCH_EVERY = 10
