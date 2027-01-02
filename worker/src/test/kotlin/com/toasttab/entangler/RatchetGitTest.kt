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

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Printed
import com.toasttab.entangler.analyzer.api.Processes
import com.toasttab.entangler.analyzer.api.TIMED_OUT
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.spotless.SpotlessAnalyzer
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val HELD = "src/Held.kt"
private const val ADDED_SINCE = "src/Added.kt"

private const val CHANGED_BY_GIT = "src/told/Held.kt"
private const val AS_HELD = "class Held\n"
private const val RATCHETING =
    """{"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["src/**/*.kt"]}], """ +
        """"ratchet": "base", "steps": [{"name": "ktlint", "state": "held"}]}"""
private const val NO_STEP_FILES = """{"bytes": "", "local": [], "fetched": []}"""
private const val NOT_SAID = "git did not say whether Spotless checks the file: "

private enum class Question(
    val command: String,
    val naming: String,
    val file: String
) {
    COMMIT("rev-parse", "base^{commit}", HELD),
    PARTING("merge-base", "", HELD),
    FILE("ls-tree", "", HELD),
    TRACKED("ls-files", "", ADDED_SINCE),
    IGNORED("check-ignore", "", ADDED_SINCE),
    NAMING("config", "", HELD),
    ATTRIBUTES("check-attr", "", HELD),
    CONTENT("hash-object", "", CHANGED_BY_GIT);

    fun asks(command: List<String>): Boolean =
        command[GIT_COMMAND] == this.command && command.any { it.endsWith(naming) }
}

private const val GIT_COMMAND = 4

private class Ratcheting(
    directory: Path,
    held: String = AS_HELD,
    format: String? = null,
    before: Ratcheting.() -> Unit = {}
) {
    val scripted = mutableMapOf<Question, () -> Printed>()

    val ran = mutableListOf<String>()
    private val engine =
        SyncedEngine(
            directory,
            """{"path": ":", "dir": "", "sections": {"spotless": {"lib": ["lib.jar"], "formats": [$RATCHETING]}}}""",
            """{"path": ":app", "dir": "app"}""",
            mapOf("held" to NO_STEP_FILES),
        )
    private val host =
        object : Host by engine.host {
            override val processes =
                object : Processes by engine.host.processes {
                    override fun run(command: List<String>, directory: Path, input: ByteArray, limit: Duration): Printed {
                        ran += command[GIT_COMMAND]
                        return scripted.entries.firstOrNull { it.key.asks(command) }?.value?.invoke()
                            ?: engine.host.processes.run(command, directory, input, limit)
                    }
                }
        }
    private val analyzer = SpotlessAnalyzer(host)

    init {
        if (format != null) {
            engine.synced.main.resolve(".git").toFile().deleteRecursively()
            engine.synced.git("init", "--quiet", "--object-format=$format")
        }
        write(HELD, held)
        write(CHANGED_BY_GIT)
        write(".git/info/attributes", "/src/told/*.kt text\n")
        before()
        engine.synced.git("add", ".")
        engine.synced.git("commit", "--quiet", "-m", "held")
        engine.synced.git("tag", "base")
    }

    fun asCommitted(relPath: String, content: String): Boolean {
        val written = engine.synced.base.resolve("named").also { it.writeText(content) }
        val name = gitOutput(engine.synced.main, listOf("hash-object", "--path", relPath, written.toString()))
        return name != null && name == gitOutput(engine.synced.main, listOf("rev-parse", "base:$relPath"))
    }

    fun write(relPath: String, content: String = AS_HELD) {
        val file = engine.synced.main.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(content)
    }

    val root: Path
        get() = engine.synced.main

    fun git(vararg arguments: String) {
        engine.synced.git(*arguments)
    }

    fun plan(relPath: String, content: String = AS_HELD): Plan =
        analyzer.plan(engine.target(relPath, content))

    fun format(relPath: String): Formatting =
        analyzer.format(engine.target(relPath, AS_HELD))

    fun unanswered(question: Question, answer: () -> Printed): Verdict {
        scripted.clear()
        scripted[question] = answer
        val plan = plan(question.file)
        scripted.clear()
        return assertInstanceOf(Plan.Run::class.java, plan, question.name).body()
    }
}

private class Converting(
    val name: String,
    val named: String,
    val held: String = AS_HELD,
    val format: String? = null,
    val more: List<String> = emptyList(),
    val before: Ratcheting.() -> Unit = {}
)

private const val HERE = "the worker"
private const val GIT = "git"
private const val WITH_CARRIAGE_RETURNS = "class Held\r\n"
private const val IDENTIFIED = "// \$Id\$\nclass Held\n"
private val ASKED_ABOUT = listOf(AS_HELD, WITH_CARRIAGE_RETURNS, "class Changed\n", "")

private fun attributed(file: String, line: String): Converting =
    Converting("$file: $line", GIT) { write(file, "$line\n") }

private fun configured(setting: String, value: String, named: String): Converting =
    Converting("$setting=$value", named) { git("config", setting, value) }

private val CONVERTINGS =
    listOf(
        Converting("nothing set", HERE),
        Converting("names of 64 characters", HERE, format = "sha256"),
        Converting("an attribute of another file", HERE) { write(".gitattributes", "/src/Other.kt text\n*.java text eol=crlf\n") },
        attributed(".gitattributes", "*.kt text"),
        attributed(".gitattributes", "* text=auto"),
        attributed(".gitattributes", "*.kt -text"),
        attributed(".gitattributes", "*.kt eol=crlf"),
        attributed(".gitattributes", "*.kt eol=lf"),
        attributed(".gitattributes", "*.kt crlf"),
        attributed(".gitattributes", "*.kt working-tree-encoding=UTF-8"),
        attributed(".gitattributes", "*.kt filter=unknown"),
        attributed("src/.gitattributes", "Held.kt text"),
        attributed(".git/info/attributes", "/src/*.kt text"),
        Converting("a filter that changes content", GIT, more = listOf("CLASS HELD\n")) {
            git("config", "filter.upper.clean", "tr a-z A-Z")
            write(".gitattributes", "*.kt filter=upper\n")
        },
        Converting("ident", GIT, held = IDENTIFIED, more = listOf(IDENTIFIED, "// \$Id: 0123abcd \$\nclass Held\n")) {
            write(".gitattributes", "*.kt ident\n")
        },
        configured("core.autocrlf", "true", GIT),
        configured("core.autocrlf", "input", GIT),
        configured("core.autocrlf", "false", HERE),
        configured("core.autocrlf", "off", HERE),
        configured("core.eol", "crlf", HERE),
        configured("core.safecrlf", "true", HERE),
        Converting("core.autocrlf without a value", GIT) {
            val config = Files.readString(root.resolve(".git/config"))
            write(".git/config", "$config[core]\n\tautocrlf\n")
        },
    )

private fun ended(exit: Int, errors: String = ""): Printed =
    Printed(exit, ByteArray(0), errors)

private fun read(plan: Plan): String =
    when (plan) {
        is Plan.Run -> if (plan.fingerprint == "unchecked") "left alone" else plan.body().note.orEmpty()
        is Plan.Skip -> if (plan.code == "jars") "checked" else plan.reason
        Plan.NotApplicable -> "not covered"
    }

private fun assertUnanswered(question: Question, verdict: Verdict, why: String) {
    assertWithMessage(question.name).that(verdict.outcome).isEqualTo(Outcome.FAILED)
    assertWithMessage(question.name).that(verdict.note).isEqualTo("$NOT_SAID$why")
    assertWithMessage(
        question.name
    ).that(listOf(verdict.unsettled, verdict.unanswered, verdict.outrun)).containsExactly(true, true, false).inOrder()
}

class RatchetGitTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `skips files matching the ratchet commit and checks changed, new and tracked files absent from it`() {
        val ratcheting = Ratcheting(temporary)

        val same = read(ratcheting.plan(HELD))
        val changed = read(ratcheting.plan(HELD, "class Changed\n"))
        val added = read(ratcheting.plan(ADDED_SINCE))
        ratcheting.scripted[Question.FILE] = { ended(0) }
        val lacked = read(ratcheting.plan(HELD))

        assertThat(listOf(same, changed, added, lacked)).containsExactly("left alone", "checked", "checked", "checked").inOrder()
    }

    @Test
    fun `ratchet decisions match git and the worker hashes only files git stores unchanged`() {
        val asked =
            CONVERTINGS.mapIndexed { index, converting ->
                val ratcheting = Ratcheting(temporary.resolve("converting$index"), converting.held, converting.format, converting.before)
                val contents = ASKED_ABOUT + converting.more
                val read = contents.map { read(ratcheting.plan(HELD, it)) }
                val namedByGit = ratcheting.ran.count { it == "hash-object" }
                val asGitNames = contents.map { if (ratcheting.asCommitted(HELD, it)) "left alone" else "checked" }
                Triple("${converting.name}: $read, $namedByGit named by git", asGitNames, if (converting.named == GIT) contents.size else 0)
            }

        assertThat(asked.map { it.first }).isEqualTo(asked.map { "${it.first.substringBefore(": [")}: ${it.second}, ${it.third} named by git" })
        assertThat(asked.filter { "left alone" !in it.second }).isEmpty()
    }

    @Test
    fun `each batch queries git once per directory and once for the hash format and lets git hash each converted file`() {
        val ratcheting = Ratcheting(temporary)
        val added = listOf("src/Added.kt", "src/More.kt", "src/Ignored.kt", "src/other/Added.kt")
        added.forEach(ratcheting::write)
        ratcheting.write(".git/info/exclude", "src/Ignored.kt\n")
        ratcheting.write("src/Staged.kt")
        ratcheting.git("add", "src/Staged.kt")
        val files = listOf(HELD, HELD, CHANGED_BY_GIT, CHANGED_BY_GIT, "src/Staged.kt") + added + added

        val read = SPANS.open().use { span -> span.during { files.map { read(ratcheting.plan(it)) } } }

        assertThat(read)
            .containsExactly(
                "left alone",
                "left alone",
                "left alone",
                "left alone",
                "checked",
                "checked",
                "checked",
                "left alone",
                "checked",
                "checked",
                "checked",
                "left alone",
                "checked",
            )
            .inOrder()
        assertThat(ratcheting.ran.groupingBy { it }.eachCount())
            .containsExactly(
                "rev-parse",
                1,
                "merge-base",
                1,
                "ls-tree",
                3,
                "ls-files",
                2,
                "check-ignore",
                2,
                "config",
                1,
                "check-attr",
                2,
                "hash-object",
                2,
            )
    }

    @Test
    fun `checks git ignores separately once for a file added after the directory check`() {
        val ratcheting = Ratcheting(temporary)
        ratcheting.write("src/Added.kt")
        ratcheting.write(".git/info/exclude", "src/Late*.kt\n")

        val read =
            SPANS.open().use { span ->
                span.during { listOf("src/Added.kt", "src/Later.kt", "src/Later.kt", "src/Last.kt").map { read(ratcheting.plan(it)) } }
            }

        assertThat(read).containsExactly("checked", "left alone", "left alone", "checked").inOrder()
        assertThat(ratcheting.ran.count { it == "check-ignore" }).isEqualTo(3)
    }

    @Test
    fun `treats the ratchet commit as missing only if git's exit code says so`() {
        val ratcheting = Ratcheting(temporary)
        ratcheting.scripted[Question.COMMIT] = { ended(1) }

        val reason = read(ratcheting.plan(HELD))

        assertThat(reason).isEqualTo("the build has Spotless ratchet from base, which git does not have here, so Spotless's tasks fail")
    }

    @Test
    fun `reports an unsettled run if any ratchet git query times out`() {
        val ratcheting = Ratcheting(temporary)

        Question.entries.forEach { question ->
            val verdict = ratcheting.unanswered(question) { ended(TIMED_OUT) }

            assertUnanswered(question, verdict, "git ${question.command} had not ended after 10 seconds")
        }
    }

    @Test
    fun `reports an unsettled run if git cannot start for any ratchet query`() {
        val ratcheting = Ratcheting(temporary)

        Question.entries.forEach { question ->
            val verdict = ratcheting.unanswered(question) { throw IOException("error=23, Too many open files in system") }

            assertUnanswered(question, verdict, "git ${question.command} could not be started (error=23, Too many open files in system)")
        }
    }

    @Test
    fun `reports git's output when any ratchet query fails`() {
        val ratcheting = Ratcheting(temporary)

        Question.entries.forEach { question ->
            val verdict = ratcheting.unanswered(question) { ended(128, "fatal: unable to read tree\nmore\n") }

            assertUnanswered(question, verdict, "git ${question.command} failed with exit 128 (fatal: unable to read tree)")
        }
    }

    @Test
    fun `retries git on the next plan instead of caching a missing answer`() {
        val ratcheting = Ratcheting(temporary)

        Question.entries.forEach { question ->
            val _ = ratcheting.unanswered(question) { ended(TIMED_OUT) }

            assertWithMessage(question.name).that(read(ratcheting.plan(question.file))).isEqualTo(
                if (question.file == ADDED_SINCE) "checked" else "left alone"
            )
        }
    }

    @Test
    fun `skips formatting and explains why when git gives no answer`() {
        val ratcheting = Ratcheting(temporary)
        ratcheting.scripted[Question.COMMIT] = { ended(TIMED_OUT) }

        val formatted = ratcheting.format(HELD)

        assertThat(
            assertInstanceOf(Formatting.Unable::class.java, formatted).reason
        ).isEqualTo("${NOT_SAID}git rev-parse had not ended after 10 seconds")
    }
}
