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

package com.toasttab.entangler.session

import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.workspace.Wirings
import java.nio.file.Path
import java.time.Duration

internal data class Told(
    val relPath: String,
    val file: Path,
    val finding: Finding,
    val doubt: String? = null,
)

internal class Wording(
    launcher: Path
) {
    private val command = word(launcher.toString())

    fun introduced(findings: List<Told>, later: Int): String =
        render("This repository's static analysis reports problems your changes introduced. Fix them now.", findings, more(later)) { it.relPath }

    fun remaining(listed: List<Told>, more: Int, files: List<Path>, checkouts: List<Path>, cwd: Path?): String {
        val have = if (files.size == 1) "1 file has" else "${files.size} files have"
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val checked = if (files.size > MAX_NAMED) checkouts else files
        val rest =
            if (more > 0) {
                "and $more more, which this prints among every finding it has for what it checks: $command check " +
                    "${checked.joinToString(" ") { named(it, within) }}\n"
            } else {
                ""
            }
        return render("entangler: $have static-analysis findings from this session. Fix them before you finish.", listed, rest) {
            from(it.file, within)
        }
    }

    fun unplaced(listed: List<Told>, more: Int, files: List<Path>, checkouts: List<Path>, cwd: Path?): String {
        val them = if (files.size == 1) "1 file" else "${files.size} files"
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val checked = if (files.size > MAX_NAMED) checkouts else files
        val rest =
            if (more > 0) {
                "and $more more, which this prints among every finding it has for what it checks: $command check " +
                    "${checked.joinToString(" ") { named(it, within) }}\n"
            } else {
                ""
            }
        return render(
            "entangler: static analysis cannot tell whether these findings in $them this session changed were there before it. " +
                "What each file held before, read beside this session's other changes, has them too or could not be analyzed, so " +
                "each was there before or comes from a change this session made to another file. Check them against your changes " +
                "before you finish.",
            listed,
            rest,
        ) { from(it.file, within) }
    }

    fun shared(listed: List<Told>, more: Int, files: List<Path>, checkouts: List<Path>, cwd: Path?): String {
        val (them, each) = if (files.size == 1) "1 file" to "it" else "${files.size} files" to "each"
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val checked = if (files.size > MAX_NAMED) checkouts else files
        val rest =
            if (more > 0) {
                "and $more more, which this prints among every finding it has for what it checks: $command check " +
                    "${checked.joinToString(" ") { named(it, within) }}\n"
            } else {
                ""
            }
        return render(
            "entangler: $them changed in a checkout this session shares with another session, and static analysis cannot tell " +
                "which session changed $each: no session edited $each with a tool, and the shell commands of more than one " +
                "session ran there when $each changed, or of none. These findings are in what changed and are counted as no " +
                "session's. Check them against your changes before you finish.",
            listed,
            rest,
        ) { from(it.file, within) }
    }

    private fun from(path: Path, within: Path?): String =
        (if (within != null && path.startsWith(within)) within.relativize(path) else path).toString().ifEmpty { "." }

    private fun named(path: Path, within: Path?): String =
        word(from(path, within))

    fun found(tasks: List<String>, findings: List<Told>, later: Int): String =
        render(
            "entangler: the analyzers behind ${tasks.joinToString(", ")} report these problems in the source files this branch changes. " +
                "The tasks in that command may cover only some of these files:",
            findings,
            more(later),
        ) { it.relPath }

    fun syncing(tasks: List<String>, syncing: Wirings.Syncing, checkout: Path): String {
        val usual = syncing.usual?.let { "That took ${it.toSeconds()} s the last time and has" } ?: "It has"
        return "entangler: a build file changed, and Gradle is being asked how the build is set up now. Until it answers, nothing can " +
            "be said of what ${tasks.joinToString(", ")} would find. $usual run for ${syncing.elapsed.toSeconds()} s. This waits for it " +
            "and then says in seconds what those tasks would find in the source files this branch changes: $command check ${word(
                checkout.toString()
            )}\n"
    }

    fun awaiting(files: List<Path>, checkouts: List<Path>, syncing: Wirings.Syncing, cwd: Path?, finishing: Boolean): String {
        val usual = syncing.usual?.let { "That took ${it.toSeconds()} s the last time and has" } ?: "It has"
        val asking =
            syncing.held?.let { "the sync that asks Gradle how the build is set up now has not started: it $it. Until it has run" }
                ?: "Gradle is being asked how the build is set up now. Until it answers"
        val time =
            if (syncing.held == null) {
                "$usual run for ${syncing.elapsed.toSeconds()} s."
            } else {
                "It was asked for ${syncing.elapsed.toSeconds()} s ago${syncing.usual?.let {
                    ", and took ${it.toSeconds()} s the last time"
                }.orEmpty()}."
            }
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val them = if (files.size == 1) "$named compiles" else "$named${if (more > 0) " and $more more" else ""} compile"
        val checked = if (more > 0) checkouts.joinToString(" ") { named(it, within) } else named
        val next =
            if (finishing) {
                "Before you finish, run this, which waits for it and then prints what the analyzers find:"
            } else {
                "What is found then reaches you with a later tool call or before you finish. This waits for it and then prints it:"
            }
        return "entangler: a build file changed, and $asking, it cannot be said whether $them for every variant the build has. $time $next " +
            "$command check $checked\n"
    }

    fun rebuilding(files: List<Path>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val them = if (files.size == 1) "$named compiles" else "$named${if (more > 0) " and $more more" else ""} compile"
        return "entangler: a build was rewriting the classes $them against while the analyzers ran, so what they find is not " +
            "known yet. Do not run their Gradle tasks for this. Once the build has ended, run $command check $named\n"
    }

    fun outrun(files: List<Path>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val them = if (files.size == 1) "$named is" else "$named${if (more > 0) " and $more more" else ""} are"
        return "entangler: source files that $them analyzed beside were written each time the analyzers were about to run, so " +
            "what they find is not known yet. Do not run their Gradle tasks for this. Once those files are no longer being " +
            "written, run $command check $named\n"
    }

    fun silent(files: List<Path>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val them = if (files.size == 1) named else "$named${if (more > 0) " and $more more" else ""}"
        return "entangler: git gave no answer each time the analyzers asked it what to check $them against, so what they find " +
            "is not known yet. Do not run their Gradle tasks for this. Run $command check $named\n"
    }

    fun unread(checkouts: List<Path>, limit: Duration, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val (them, there) = if (checkouts.size == 1) "1 checkout" to "it" else "${checkouts.size} checkouts" to "them"
        return "entangler: $them could not be read within ${limit.toSeconds()} s, so it is not known yet which source files this " +
            "session's shell commands changed in $there, nor what the analyzers find in its changes there. That is read once git " +
            "answers, and what is found reaches you with a later tool call. If you changed source files there, run this before you " +
            "finish: $command check ${checkouts.joinToString(" ") { named(it, within) }}\n"
    }

    fun unanswered(checkouts: List<Path>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val (them, there) = if (checkouts.size == 1) "1 checkout" to "it" else "${checkouts.size} checkouts" to "them"
        return "entangler: git could not report on $them, so it is not known which source files this session's shell commands " +
            "changed in $there, nor what the analyzers find in its changes there: ${checkouts.joinToString(" ") { named(it, within) }}\n" +
            "This is not said again until git has answered. If you changed source files there, name each to this before you " +
            "finish: $command check <file>...\n"
    }

    fun lost(checkouts: List<Path>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val (them, there) = if (checkouts.size == 1) "1 checkout was" to "it" else "${checkouts.size} checkouts were" to "them"
        return "entangler: git could not tell which commit $them at when this session came to $there, so it is not known which " +
            "source files the commits made there between then and git's first answer changed, nor what the analyzers find in " +
            "those changes: ${checkouts.joinToString(" ") { named(it, within) }}\n" +
            "This is not said again. If this session committed changes to source files there before now, name each to this " +
            "before you finish: $command check <file>...\n"
    }

    fun unfinished(files: List<Path>, checkouts: List<Path>, cwd: Path?, before: String = "you finish"): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val them = if (more > 0) "$named and $more more" else named
        val checked = if (more > 0) checkouts.joinToString(" ") { named(it, within) } else named
        return "entangler: static analysis of $them is not finished, so what it finds is not known yet. Before $before, run " +
            "this, which waits for it and then prints what the analyzers find: $command check $checked\n"
    }

    fun unanalyzed(files: List<Path>, said: String, why: Why, builders: List<String>, tasks: List<String>, checkout: Path, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val shown = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val named = shown + if (more > 0) " and $more more" else ""
        val reason = if (said.isEmpty()) "" else ": ${said.trimEnd('.')}"
        val build =
            when (builders.size) {
                0 -> ""
                1 -> " This Gradle task builds what they lack: ${builders.single()}."
                else -> " These Gradle tasks build what they lack: ${builders.joinToString(", ")}."
            }
        val run = if (tasks.isEmpty()) "Their Gradle tasks check it." else "These Gradle tasks check it: ${tasks.joinToString(", ")}."
        return when (why) {
            Why.FAILED ->
                "entangler: static analysis could not be completed here for $named$reason. When that is not an error in the " +
                    "change, the classes it names have not been built here, and what the analyzers would find is not known.$build $run\n"

            Why.SKIPPED ->
                "entangler: static analysis did not run here on $named$reason. What the analyzers would find is not known.$build $run\n"

            Why.UNTRACED -> {
                val them = if (files.size == 1) "it" else "them"
                "entangler: what $named held before this session changed $them is not known, so it is not known which of the " +
                    "findings in $them now are from this session. This prints every finding it has for $them: $command check " +
                    "${if (more > 0) named(checkout, within) else shown}\n"
            }

            Why.EARLIER -> {
                val known = if (said.isEmpty()) ", so it" else "$reason. So it"
                val them = if (files.size == 1) "it" else "them"
                "entangler: static analysis could not be completed for what $named held before this session changed $them$known " +
                    "is not known which of the findings in $them now are from this session.$build This prints every finding it " +
                    "has for $them: $command check ${if (more > 0) named(checkout, within) else shown}\n"
            }
        }
    }

    fun unbuilt(files: List<Path>, unbuilt: List<Unbuilt>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) } + if (more > 0) " and $more more" else ""
        val tasks = unbuilt.mapNotNull { it.builder }.distinct()
        val build =
            when (tasks.size) {
                0 -> "Compile them with Gradle first."
                1 -> "This Gradle task builds them: ${tasks.single()}."
                else -> "These Gradle tasks build them: ${tasks.joinToString(", ")}."
            }
        val checked = "${if (files.size == 1) "The file is" else "The files are"} checked again here once they are built."
        val (older, absent) = unbuilt.partition { it.behind != null }
        val lacking =
            listOfNotNull(
                absent.takeIf { it.isNotEmpty() }?.joinToString(", ", "that no worktree of this repository has built: ") { it.named },
                older.takeIf { it.isNotEmpty() }?.joinToString(", ", "that are behind their sources: ") { "${it.named} (${it.behind})" },
            )
        val which = lacking.joinToString(", and classes ")
        val them = if (files.size == 1) "it" else "them"
        return "entangler: $named ${if (files.size == 1) "uses" else "use"} classes $which. " +
            "The analyzers that resolve types cannot check $them until those are built, " +
            "and the unresolved references may not be errors in your change. $build $checked\n"
    }

    fun unchecked(analyzer: String, unchecked: Unchecked, said: String?): String {
        val rules = unchecked.rules.joinToString(", ")
        val why = said?.trim()?.trimEnd('.')?.takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
        val task = unchecked.task?.let { "Only $it reports them." } ?: "Only the module's $analyzer task reports them."
        return "entangler: $analyzer here cannot check $rules in ${unchecked.module}$why. Findings from those rules do not come from " +
            "entangler while that is so. $task\n"
    }

    fun others(agent: String?, files: List<Path>, cwd: Path?): String {
        val within = cwd?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val more = files.size - MAX_NAMED
        val named = files.take(MAX_NAMED).joinToString(" ") { named(it, within) }
        val them = if (more > 0) "$named and $more more" else named
        val have = if (files.size == 1) "has" else "have"
        val whose = agent?.let { "subagent $it" } ?: "one of the subagents that are running"
        return "entangler: $them, which $whose changed, $have static-analysis findings from this session. That agent is still " +
            "running: it is told of them at its own tool calls and held for them at its end, so they are not yours to fix. They are " +
            "yours once it has stopped with them.\n"
    }

    fun unconfigured(said: String): String =
        "entangler: Gradle cannot configure this build as the checkout is now, so no Gradle task will run and the analyzers here read " +
            "the build as it was before. Gradle says:\n$said\n"

    fun notNeeded(tasks: List<String>, files: Int): String {
        val changed = if (files == 1) "1 source file" else "$files source files"
        val repeats = if (tasks.size == 1) "repeats" else "repeat"
        val them = if (tasks.size == 1) "it" else "them"
        return "entangler: ${tasks.joinToString(", ")} in that command $repeats analyzers that found no problems in the $changed this " +
            "branch changes. Leave $them out of later commands. To check for yourself in seconds: $command check <file or directory>... " +
            "${gate("format")}\n"
    }

    fun standing(tasks: List<String>, also: List<String>, exceptions: List<String>): String? {
        if (tasks.isEmpty()) {
            return null
        }
        val more = also.joinToString("") { " $it" }
        val exception = exceptions.joinToString("") { " One exception: $it" }
        return "entangler: the analyzers behind the Gradle tasks ${tasks.joinToString(", ")} check each source file you change, by an " +
            "edit or through the shell. Their findings on your changes reach you with a later tool call or before you finish. Do not " +
            "run those tasks through Gradle, not even as a last check, nor an umbrella task that includes them, such as check or " +
            "build: they repeat these analyzers and take minutes. Run the tasks you do need by name.$more$exception To verify in " +
            "seconds: $command check <file or directory>... ${gate("$command format")}\n"
    }

    private fun gate(format: String): String =
        "A directory stands for the files under it that the branch changes and an analyzer covers, so check . at the checkout's " +
            "root checks the whole change. It exits non-zero when something is wrong, and $format takes the same arguments."

    private fun more(count: Int): String =
        if (count > 0) "and $count more\n" else ""

    private fun render(header: String, findings: List<Told>, rest: String, called: (Told) -> String): String =
        buildString {
            append(header).append('\n')
            findings.groupBy(called) { it.finding }.forEach { (path, list) ->
                append(path).append('\n')
                list.forEach { append("  ${it.line}:${it.column} ${it.analyzer} ${it.rule}: ${it.message.take(MAX_MESSAGE)}\n") }
            }
            append(rest)
            findings.filter { it.doubt != null }.groupBy(called).forEach { (path, list) ->
                val readers = list.map { it.finding.analyzer }.distinct().joinToString(", ")
                append("$path has compiler errors here (${list.first().doubt.orEmpty().trimEnd('.')}), and $readers read the names in ")
                append("them as unresolved. What $readers found in it is what it finds in the file as it is. A check that needs one ")
                append("of those names may find something else once the file compiles.\n")
            }
            val unformatted = findings.filter { it.finding.rule == UNFORMATTED }.map { it.file }.distinct()
            if (unformatted.isNotEmpty()) {
                append("A formatter changes more than the line shown. Run this command and do not format by hand.\n")
                append("To format: $command format ${unformatted.joinToString(" ") { word(it.toString()) }}\n")
            }
        }
}

internal const val MAX_TOLD = 15

internal const val MAX_NAMED = 5
private const val MAX_MESSAGE = 300
private val PLAIN_WORD = Regex("""[\w@%+=:,./-]+""")

private fun word(text: String): String =
    if (PLAIN_WORD.matches(text)) text else "'${text.replace("'", "'\\''")}'"
