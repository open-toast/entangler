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
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.cli.Check
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val TIDY = "class A\n"
private const val ASSERTING = "class B {\n    val b = name!!\n    val c = other!!\n}\n"
private const val NAMED = "Next: name paths that exist in a checkout, then run it again."
private const val LISTED = "Next: name the files to check, then run it again."
private const val PASSED = "entangler: check passed: 1 file, 0 findings, 0 files not analyzed\n"

private class Reading(
    private val waited: () -> Boolean
) : Analyzer {
    override val id = "reading"

    override fun plan(target: Target): Plan =
        when {
            !target.relPath.endsWith(".kt") && !target.relPath.endsWith(".sh") -> Plan.NotApplicable

            "unbuilt" in target.content -> Plan.Skip("classpath", "nothing is built yet", tasks(target.content), "// sync" in target.content)

            else ->
                Plan.Run("reading", null) {
                    val found =
                        target.content.lines().mapIndexedNotNull { index, line ->
                            if ("!!" in line) Finding("reading", "Asserted", "asserts a value is not null", index + 1, 1) else null
                        }
                    val errors =
                        target.content.lines().mapIndexedNotNull { index, line ->
                            line.substringAfter("// error ", "").takeIf(String::isNotEmpty)?.let {
                                Finding("kotlin", "UNRESOLVED", it, index + 1, 4)
                            }
                        }
                    when {
                        errors.isNotEmpty() ->
                            Verdict(
                                Outcome.DEGRADED,
                                found,
                                "${errors.size} compiler errors, first at 1:4",
                                compiler = errors,
                                doubt = "the build may have code yet to generate".takeIf { "generated" in target.content },
                                unbuilt = listOfNotNull(FIXTURES.takeIf { "Fixture" in target.content }),
                            )

                        "// rebuilt" in target.content ->
                            Verdict(
                                Outcome.FAILED,
                                emptyList(),
                                "a build was rewriting the classes",
                                unsettled = true
                            )

                        "// unsettled" in target.content && !waited() -> unsettled(SETTLES)

                        "// restless" in target.content -> unsettled(NOW.plus(Duration.ofHours(1)))

                        "// unanswered" in target.content ->
                            Verdict(Outcome.FAILED, emptyList(), "git did not say", unsettled = true, unanswered = true)

                        "// outrun" in target.content ->
                            Verdict(Outcome.FAILED, emptyList(), "Other.kt was written", unsettled = true, outrun = true)

                        "broken" in target.content -> Verdict(Outcome.DEGRADED, emptyList(), "not built here")

                        "crashes" in target.content -> Verdict(Outcome.FAILED, emptyList(), "the run ended early")

                        else -> Verdict(Outcome.OK, found)
                    }
                }
        }
}

private val NOW: Instant = Instant.parse("2027-01-01T00:00:00Z")
private val SETTLES: Instant = NOW.plusMillis(1_500)

private fun unsettled(settles: Instant): Verdict =
    Verdict(Outcome.FAILED, emptyList(), "a build was rewriting the classes", unsettled = true, settles = settles)

private val FIXTURES = Unbuilt("lib", "debug test fixtures", emptyList(), ":lib:compileDebugTestFixturesKotlin", "tools")

private fun tasks(content: String): List<String> =
    content.lines().mapNotNull { line -> line.substringAfter("// task ", "").takeIf(String::isNotEmpty) }

class CheckTest(
    @TempDir temporary: Path
) {
    private val synced = SyncedRepository(temporary)
    private val home = synced.home
    private val paused = mutableListOf<Duration>()
    private val scheduler =
        Scheduler(
            analyzers = listOf(Reading { paused.isNotEmpty() }),
            cache = ResultCache(100),
            warmUpRuns = 0,
            stats = Stats(Journal(home.logs, "stats"), InstantSource.system()) { _, failure -> throw failure },
            history = SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
            holders = Holders(8),
            now = ::monotonic,
            deadlines = Never,
            runLimit = Duration.ofMinutes(5),
            stalled = {},
            ended = {},
            onError = { _, failure -> throw failure },
        )
    private val check = Check(Worktrees(SPANS, Unwatched, USER_HOME), synced.wirings(), scheduler, InstantSource.fixed(NOW)) { paused += it }
    private val sources = synced.main.resolve("app/src").createDirectories()

    private fun source(name: String, content: String): Path =
        sources.resolve(name).also { it.writeText(content) }

    private fun branchFromHere() {
        synced.git("update-ref", "refs/remotes/origin/main", "HEAD")
        synced.git("symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    }

    @Test
    fun `check ends with a pass message when all analyzers finish without findings`() {
        val printed = check.print(listOf(source("A.kt", TIDY), source("notes.txt", "no analyzer covers this\n")))

        assertThat(printed).startsWith("app/src/A.kt\n  reading    OK ")
        assertThat(printed).endsWith("app/src/notes.txt\nentangler: check passed: 2 files, 0 findings, 0 files not analyzed\n")
    }

    @Test
    fun `check ends with a problem summary and a count of findings`() {
        val printed = check.print(listOf(source("A.kt", TIDY), source("B.kt", ASSERTING)))

        assertThat(printed).contains("    2:1 Asserted: asserts a value is not null\n")
        assertThat(printed).endsWith("\nentangler: check found problems: 2 files, 2 findings, 0 files not analyzed\n")
    }

    @Test
    fun `counts a file as unanalyzed if a covering analyzer cannot run, compile or finish`() {
        val files = listOf(source("A.kt", "// unbuilt\n"), source("B.kt", "// broken\n"), source("C.kt", "// crashes\n"), source("D.kt", TIDY))

        val printed = check.print(files)

        assertThat(printed).contains("SKIPPED   0.0 ms    nothing is built yet\n")
        assertThat(printed).endsWith("\nentangler: check incomplete: 4 files, 0 findings, 3 files not analyzed\n")
        assertThat(check.print(files + listOf(source("E.kt", ASSERTING))))
            .endsWith("\nentangler: check found problems: 5 files, 2 findings, 3 files not analyzed\n")
    }

    @Test
    fun `counts files as unanalyzed if the current build fails to sync but excludes files no analyzer covers`() {
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)

        val printed = check.print(listOf(source("A.kt", TIDY), source("notes.txt", "")))

        assertThat(
            printed
        ).contains("app/src/A.kt\n  not synced: its build logic has no synced model, so the analyzers read the build as it was\n")
        assertThat(printed).endsWith(
            "app/src/notes.txt\nentangler: check incomplete: 2 files, 0 findings, 1 file not analyzed. Next: run entangle sync, then run it again.\n"
        )
    }

    @Test
    fun `a missing path or one outside all checkouts fails the check regardless of other files`() {
        val gone = sources.resolve("Gone.kt")
        val outside = synced.base.resolve("Outside.kt").also { it.writeText(TIDY) }

        val printed = check.print(listOf(gone, outside, source("B.kt", ASSERTING)))

        assertThat(printed).startsWith("$gone: no such file\n$outside: not in a git checkout with a Gradle wrapper\napp/src/B.kt\n")
        assertThat(printed).endsWith("\nentangler: check failed: 1 file, 2 findings, 0 files not analyzed, 2 paths not checked. $NAMED\n")
    }

    @Test
    fun `rejects relative check paths without resolving them against the worker's working directory`() {
        val relative = Path.of("").toAbsolutePath().relativize(source("B.kt", ASSERTING))

        assertThat(check.print(listOf(relative)))
            .isEqualTo(
                "$relative: not an absolute path, and the worker does not know the directory it was typed in\n" +
                    "entangler: check failed: 0 files, 0 findings, 0 files not analyzed, 1 path not checked. $NAMED\n"
            )
    }

    @Test
    fun `checks a file once even if listed twice or alongside its directory`() {
        branchFromHere()
        val file = source("A.kt", TIDY)

        val printed = check.print(listOf(file, synced.main, file))

        assertThat(printed.lines().filter { it == "app/src/A.kt" }).hasSize(1)
        assertThat(printed).endsWith(PASSED)
    }

    @Test
    fun `checks all files changed under the directory on the branch that any analyzer covers`() {
        branchFromHere()
        source("A.kt", TIDY)
        synced.main.resolve("tools").createDirectories().resolve("run.sh").writeText(ASSERTING)
        synced.main.resolve("tools/large.sh").writeText(ASSERTING + "# filler\n".repeat(120_000))
        synced.main.resolve("docs").createDirectories().resolve("notes.md").writeText(ASSERTING)

        val printed = check.print(listOf(synced.main))

        assertThat(printed.lines().filter { !it.startsWith(" ") }).containsExactly(
            "app/src/A.kt",
            "tools/run.sh",
            "entangler: check found problems: 2 files, 2 findings, 0 files not analyzed",
            "",
        )
    }

    @Test
    fun `passes without checking files when no analyzer covers the branch changes in the directory`() {
        branchFromHere()
        val said =
            "the branch changes no file here that an analyzer covers\n" +
                "entangler: check passed: 0 files, 0 findings, 0 files not analyzed\n"
        val docs = synced.main.resolve("docs").createDirectories()

        val unchanged = check.print(listOf(synced.main))
        docs.resolve("notes.md").writeText(ASSERTING)
        val uncovered = check.print(listOf(docs))

        assertThat(unchanged).isEqualTo("${synced.main}: $said")
        assertThat(uncovered).isEqualTo("$docs: $said")
    }

    @Test
    fun `prints and counts named files no analyzer covers and fails the check for unreadable files`() {
        val notes = source("notes.md", ASSERTING)
        val locked = source("Locked.kt", TIDY)
        Files.setPosixFilePermissions(locked, emptySet())
        assumeFalse(Files.isReadable(locked))

        val printed = check.print(listOf(notes, locked))

        assertThat(printed).isEqualTo(
            "app/src/notes.md\n$locked: unreadable\n" +
                "entangler: check failed: 1 file, 0 findings, 0 files not analyzed, 1 path not checked. $NAMED\n"
        )
    }

    @Test
    fun `with no base branch check scans uncommitted changes in the directory and fails`() {
        source("A.kt", TIDY)
        val said = "${synced.main}: git names no default branch of origin to compare with, so only uncommitted changes were read\n"

        val printed = check.print(listOf(synced.main))

        assertThat(printed).startsWith("${said}app/src/A.kt\n")
        assertThat(printed).endsWith("\nentangler: check failed: 1 file, 0 findings, 0 files not analyzed, 1 path not checked. $LISTED\n")
        assertThat(check.print(listOf(synced.main.resolve("gradle")))).startsWith("${synced.main.resolve("gradle")}: git names no default")
    }

    @Test
    fun `directory check fails if git truncates the list of new files`() {
        branchFromHere()
        val added = synced.main.resolve("added").createDirectories()
        repeat(5_001) { added.resolve("$it.txt").writeText("") }

        val printed = check.print(listOf(synced.main))

        assertThat(
            printed
        ).startsWith("${synced.main}: git lists only some of the new files here, so not every file the branch changes was read\n")
        assertThat(printed).endsWith("entangler: check failed: 0 files, 0 findings, 0 files not analyzed, 1 path not checked. $LISTED\n")
    }

    @Test
    fun `directories outside all checkouts fail`() {
        assertThat(check.print(listOf(synced.base))).isEqualTo(
            "${synced.base}: not in a git checkout with a Gradle wrapper\n" +
                "entangler: check failed: 0 files, 0 findings, 0 files not analyzed, 1 path not checked. $NAMED\n"
        )
    }

    @Test
    fun `prints each compiler error under its analyzer and counts errors in the summary`() {
        val errors = (1..5).joinToString("") { "val v$it = gone$it() // error Unresolved reference 'gone$it'.\n" }
        val file = source("A.kt", errors + "val asserted = name!!\n")

        val printed = check.print(listOf(file))

        assertThat(printed.lines().drop(1).map { it.replace(Regex("""\d+\.\d ms +"""), "") })
            .containsExactly(
                "  reading    DEGRADED  5 compiler errors, first at 1:4",
                "    6:1 Asserted: asserts a value is not null",
                "    1:4 UNRESOLVED: Unresolved reference 'gone1'.",
                "    2:4 UNRESOLVED: Unresolved reference 'gone2'.",
                "    3:4 UNRESOLVED: Unresolved reference 'gone3'.",
                "    4:4 UNRESOLVED: Unresolved reference 'gone4'.",
                "    5:4 UNRESOLVED: Unresolved reference 'gone5'.",
                "entangler: check found problems: 1 file, 1 finding, 1 file not analyzed, 5 compiler errors",
                "",
            )
            .inOrder()
    }

    @Test
    fun `explains why the build might omit compiler errors and counts the file as unanalyzed`() {
        val file = source("A.kt", "// generated\nval made = Made() // error Unresolved reference 'Made'.\n")

        val printed = check.print(listOf(file))

        assertThat(printed).contains(
            "1 compiler errors, first at 1:4 A build may not report these errors: the build may have code yet to generate.\n" +
                "    2:4 UNRESOLVED: Unresolved reference 'Made'.\n"
        )
        assertThat(printed).endsWith("entangler: check incomplete: 1 file, 0 findings, 1 file not analyzed, 1 compiler error\n")
    }

    @Test
    fun `incomplete check summary lists each suggested Gradle task once and truncates long lists`() {
        val one = source("A.kt", "// unbuilt\n// task :app:generateDebugAndroidTestLintModel\n")
        val same = source("B.kt", "// unbuilt\n// task :app:generateDebugAndroidTestLintModel\n// task :rules:jar\n")
        val fixtures = source("C.kt", "val fixture = Fixture() // error Unresolved reference 'Fixture'.\n")
        val many = source("D.kt", "// unbuilt\n" + (1..3).joinToString("") { "// task :lib$it:jar\n" })
        val counts = "entangler: check incomplete: 3 files, 0 findings, 3 files not analyzed, 1 compiler error"
        val tasks = ":app:generateDebugAndroidTestLintModel, :rules:jar, :lib:compileDebugTestFixturesKotlin in the build at tools"

        assertThat(check.print(listOf(one, same, fixtures))).endsWith("\n$counts. Next: run $tasks with Gradle, then run it again.\n")
        assertThat(check.print(listOf(one, same, fixtures, many))).endsWith(
            "4 files not analyzed, 1 compiler error. Next: run $tasks, :lib1:jar and 2 more with Gradle, then run it again.\n"
        )
    }

    @Test
    fun `waits for recently written classes to settle and reports the check result`() {
        val printed = check.print(listOf(source("A.kt", "// unsettled\n")))

        assertThat(paused).containsExactly(Duration.ofMillis(1_500))
        assertThat(printed).startsWith("app/src/A.kt\n  reading    OK ")
        assertThat(printed).endsWith("entangler: check passed: 1 file, 0 findings, 0 files not analyzed\n")
    }

    @Test
    fun `waits once for up to 2 s and reports a rebuild if classes are still unsettled`() {
        val printed = check.print(listOf(source("A.kt", "// restless\n"), source("B.kt", TIDY)))

        assertThat(paused).containsExactly(Duration.ofSeconds(2))
        assertThat(printed).contains("  reading    FAILED ")
        assertThat(printed).endsWith("1 file not analyzed. Next: let the build that is running end, then run it again.\n")
    }

    @Test
    fun `incomplete check summary suggests syncing or waiting for the build only when notes call for it`() {
        val unsynced = source("A.kt", "// unbuilt\n// sync\n// task :app:jar\n")
        val rebuilt = source("B.kt", "// rebuilt\n")
        val unnamed = source("C.kt", "// crashes\n")

        assertThat(check.print(listOf(unsynced, rebuilt))).endsWith(
            "2 files not analyzed. Next: run :app:jar with Gradle; run entangle sync; let the build that is running end, then run it again.\n"
        )
        assertThat(check.print(listOf(source("E.kt", "// outrun\n")))).endsWith(
            "1 file not analyzed. Next: wait until the files it names are no longer being written, then run it again.\n"
        )
        assertThat(
            check.print(listOf(source("F.kt", "// unanswered\n")))
        ).endsWith("1 file not analyzed. Next: see that git answers in the checkout, then run it again.\n")
        assertThat(check.print(listOf(unnamed))).endsWith("entangler: check incomplete: 1 file, 0 findings, 1 file not analyzed\n")
        assertThat(check.print(listOf(unsynced, source("D.kt", ASSERTING))))
            .endsWith("entangler: check found problems: 2 files, 2 findings, 1 file not analyzed\n")
    }
}
