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

package com.toasttab.entangler.cli

import com.toasttab.entangler.Home
import com.toasttab.entangler.Journal
import com.toasttab.entangler.Mode
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Stats
import com.toasttab.entangler.SyncRoute
import com.toasttab.entangler.harness.Harness
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktrees
import java.nio.file.Path
import java.time.Duration

internal class Commands(
    private val home: Home,
    private val userHome: Path,
    private val settings: Settings,
    private val stats: Stats,
    private val events: Journal,
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val status: Status,
    private val check: Check,
    private val format: Format,
    private val compiled: Compiled,
    private val harnesses: List<Harness>,
) {
    fun run(words: List<String>): Reply =
        if (words.firstOrNull() == "stop") Reply("stopping\n", 0) else Reply(answer(words))

    private fun answer(words: List<String>): String =
        when (words.firstOrNull()) {
            "status" -> status.render()

            "ping" -> "${ProcessHandle.current().pid()}\n"

            "report" -> Report.render(events.file)

            "stats" -> {
                stats.flush()
                stats.report(words.getOrNull(1)?.toLongOrNull()?.let(Duration::ofHours) ?: STATS_WINDOW)
            }

            "check" -> check.print(words.drop(1).map(Path::of))

            "format" -> format.rewrite(words.drop(1).map(Path::of))

            "classpath" ->
                words.getOrNull(1)?.let { compiled.print(Path.of(it), words.getOrNull(2) == "lint") }
                    ?: "usage: classpath <file> [lint]\n"

            "mode" -> mode(words.getOrNull(1))

            "route" -> route(words.getOrNull(1))

            "sync" -> words.getOrNull(1)?.let { sync(Path.of(it)) } ?: "usage: sync <path in the repository>\n"

            "install" -> install(words.drop(1))

            "reinstall" -> said(listOf(installer().refresh()))

            "uninstall" -> said(listOf(installer().remove()))

            else -> "commands: status report stats check format classpath sync mode route install reinstall uninstall stop\n"
        }

    private fun mode(requested: String?): String {
        val mode = if (requested == null) settings.mode() else settings.mode(requested)
        return if (mode == null) "expected one of ${Mode.entries.joinToString(" ") { it.name.lowercase() }}\n" else "${mode.name.lowercase()}\n"
    }

    private fun route(requested: String?): String {
        if (requested != null && settings.route(requested) == null) {
            return "expected one of ${SyncRoute.entries.joinToString(" ") { it.name.lowercase() }}\n"
        }
        return "${settings.route().name.lowercase()}, from ${settings.routeSource()}\n"
    }

    private fun sync(path: Path): String {
        if (!path.isAbsolute) {
            return unplaced(path)
        }
        val worktree = worktrees.at(path) ?: return outside(path)
        return wirings.sync(worktree)
    }

    private fun installer(): Install =
        Install(home, userHome, harnesses)

    private fun install(words: List<String>): String {
        val install = installer()
        install.link()?.let { return "$it\n" }
        val written =
            words.ifEmpty { harnesses.map { it.name } }.map { name ->
                harnesses.firstOrNull { it.name == name }?.let(install::install) ?: "unknown harness $name"
            }
        return said(written + STARTS)
    }

    private fun said(results: List<String>): String =
        results.flatMap { it.lines() }.filter(String::isNotEmpty).distinct().joinToString("") { "$it\n" }
}

internal class Reply(
    val text: String,
    val exit: Int? = null,
)

internal fun outside(path: Path): String =
    "$path: not in a git checkout with a Gradle wrapper\n"

internal fun unplaced(path: Path): String =
    "$path: not an absolute path, and the worker does not know the directory it was typed in\n"

private const val STARTS =
    "entangler now works in every git checkout with a Gradle wrapper at its root. The first time a session changes a file in a " +
        "checkout, its Gradle builds are synced in the background, which takes a minute or two."
private val STATS_WINDOW = Duration.ofHours(24)
