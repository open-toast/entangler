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
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.analyzer.lint.LintStandIn
import com.toasttab.entangler.session.Told
import com.toasttab.entangler.session.Why
import com.toasttab.entangler.session.Wording
import com.toasttab.entangler.workspace.Wirings
import org.junit.jupiter.api.Test
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

private const val GATE =
    "A directory stands for the files under it that the branch changes and an analyzer covers, so check . checks what the branch " +
        "changes under the directory it runs in, whichever session changed it. It exits non-zero when something is wrong, and " +
        "format takes the same arguments."

private fun told(relPath: String, rule: String, line: Int): Told =
    Told(relPath, Path.of("/work/$relPath"), Finding("detekt", rule, "says so", line, 3))

class WordingTest {
    private val wording = Wording(Path.of("/opt/my tools/bin/entangle"))

    @Test
    fun `lists waiting files, current and last sync times or why sync hasn't started, and the wait command`() {
        val first = Wirings.Syncing(Duration.ofSeconds(3), null, Instant.EPOCH)
        val later = Wirings.Syncing(Duration.ofSeconds(12), Duration.ofSeconds(40), Instant.EPOCH)
        val held =
            Wirings.Syncing(
                Duration.ofSeconds(12),
                Duration.ofSeconds(40),
                Instant.EPOCH,
                "begins after the sync of /other ., which has run for 90 s",
            )
        val files = (1..6).map { Path.of("/work/app/F$it.kt") }
        val changed =
            "entangler: a build file changed, and Gradle is being asked how the build is set up now. Until it answers, it cannot be " +
                "said whether"

        assertThat(wording.awaiting(files.take(1), first, Path.of("/work"), finishing = false)).isEqualTo(
            "$changed app/F1.kt compiles for every variant the build has. It has run for 3 s. What is found then reaches you with a later " +
                "tool call or before you finish. This waits for it and then prints it: '/opt/my tools/bin/entangle' check app/F1.kt\n"
        )
        assertThat(wording.awaiting(files.take(2), later, null, finishing = true)).isEqualTo(
            "$changed /work/app/F1.kt /work/app/F2.kt compile for every variant the build has. That took 40 s the last time and has run " +
                "for 12 s. Before you finish, run this, which waits for it and then prints what the analyzers find: " +
                "'/opt/my tools/bin/entangle' check /work/app/F1.kt /work/app/F2.kt\n"
        )
        assertThat(wording.awaiting(files.take(1), held, Path.of("/work"), finishing = false)).isEqualTo(
            "entangler: a build file changed, and the sync that asks Gradle how the build is set up now has not started: it begins after " +
                "the sync of /other ., which has run for 90 s. Until it has run, it cannot be said whether app/F1.kt compiles for every " +
                "variant the build has. It was asked for 12 s ago, and took 40 s the last time. What is found then reaches you with a " +
                "later tool call or before you finish. This waits for it and then prints it: '/opt/my tools/bin/entangle' check app/F1.kt\n"
        )
        assertThat(wording.awaiting(files, first, null, finishing = true)).contains("/work/app/F5.kt and 1 more compile for every variant")
        assertThat(
            wording.awaiting(files, first, null, finishing = true)
        ).endsWith(
            "'/opt/my tools/bin/entangle' check /work/app/F1.kt /work/app/F2.kt /work/app/F3.kt /work/app/F4.kt /work/app/F5.kt /work/app/F6.kt\n"
        )
    }

    @Test
    fun `lists the file, compiler errors and affected analyzers after the findings`() {
        val lint =
            Told(
                "app/A.kt",
                Path.of("/work/app/A.kt"),
                Finding("lint", "Hardcoded", "names a currency", 4, 1),
                "2 compiler errors, first at 3:1."
            )
        val findings =
            listOf(told("app/A.kt", "Marked", 1), lint, lint.copy(finding = lint.finding.copy(line = 5)), told("app/B.kt", "Marked", 1))

        val lines = wording.introduced(findings, 1).lines()

        assertThat(lines.drop(1))
            .containsExactly(
                "app/A.kt",
                "  1:3 detekt Marked: says so",
                "  4:1 lint Hardcoded: names a currency",
                "  5:1 lint Hardcoded: names a currency",
                "app/B.kt",
                "  1:3 detekt Marked: says so",
                "and 1 more",
                "app/A.kt has compiler errors here (2 compiler errors, first at 3:1), and lint read the names in them as unresolved. " +
                    "What lint found in it is what it finds in the file as it is. A check that needs one of those names may find " +
                    "something else once the file compiles.",
                "",
            )
            .inOrder()
    }

    @Test
    fun `groups findings by file and counts the rest`() {
        val findings = (1..2).map { told("app/A.kt", "Marked", it) } + told("app/B.kt", "Marked", 1)

        val lines = wording.introduced(findings, 3).lines()

        assertThat(lines.first()).isEqualTo("This repository's static analysis reports problems your changes introduced. Fix them now.")
        assertThat(lines.drop(1))
            .containsExactly(
                "app/A.kt",
                "  1:3 detekt Marked: says so",
                "  2:3 detekt Marked: says so",
                "app/B.kt",
                "  1:3 detekt Marked: says so",
                "and 3 more",
                "",
            )
            .inOrder()
        assertThat(wording.introduced(findings, 0)).doesNotContain("more")
    }

    @Test
    fun `lists files left unchecked at turn end with the reason and the tasks that check them`() {
        val files = listOf("/work/app/A.kt", "/work/app/B.kt").map(Path::of)
        val said = "2 compiler errors, first at 3:1 Unresolved reference 'x'."

        assertThat(
            wording.unanalyzed(files, said, Why.FAILED, emptyList(), listOf("lint", "detektMain"), Path.of("/work"))
        ).isEqualTo(
            "entangler: static analysis could not be completed here for app/A.kt app/B.kt: 2 compiler errors, first at 3:1 " +
                "Unresolved reference 'x'. When that is not an error in the change, the classes it names have not been built " +
                "here, and what the analyzers would find is not known. These Gradle tasks check it: lint, detektMain.\n"
        )
        assertThat(wording.unanalyzed(files.take(1), "", Why.FAILED, emptyList(), emptyList(), null)).isEqualTo(
            "entangler: static analysis could not be completed here for /work/app/A.kt. When that is not an error in the change, " +
                "the classes it names have not been built here, and what the analyzers would find is not known. Their " +
                "Gradle tasks check it.\n"
        )
    }

    @Test
    fun `the Stop hook lists files with no reliable baseline and the command to print their findings`() {
        val files = (1..6).map { Path.of("/work/app/F$it.kt") }
        val work = Path.of("/work")

        assertThat(wording.unanalyzed(files.take(2), "1 compiler errors.", Why.EARLIER, emptyList(), emptyList(), work)).isEqualTo(
            "entangler: static analysis could not be completed for what app/F1.kt app/F2.kt held before this session changed " +
                "them: 1 compiler errors. So it is not known which of the findings in them now are from this session. This prints " +
                "every finding it has for them: '/opt/my tools/bin/entangle' check app/F1.kt app/F2.kt\n"
        )
        assertThat(wording.unanalyzed(files, "", Why.EARLIER, listOf(":app:classes"), emptyList(), work)).isEqualTo(
            "entangler: static analysis could not be completed for what app/F1.kt app/F2.kt app/F3.kt app/F4.kt app/F5.kt and 1 " +
                "more held before this session changed them, so it is not known which of the findings in them now are from this " +
                "session. This Gradle task builds what they lack: :app:classes. This prints every finding it has for them: " +
                "'/opt/my tools/bin/entangle' check app/F1.kt app/F2.kt app/F3.kt app/F4.kt app/F5.kt app/F6.kt\n"
        )
    }

    @Test
    fun `the Stop hook lists files with unknown original content and the command to print current findings`() {
        val files = (1..6).map { Path.of("/work/app/F$it.kt") }
        val work = Path.of("/work")

        assertThat(wording.unanalyzed(files.take(1), "", Why.UNTRACED, emptyList(), emptyList(), work)).isEqualTo(
            "entangler: what app/F1.kt held before this session changed it is not known, so it is not known which of the findings " +
                "in it now are from this session. This prints every finding it has for it: '/opt/my tools/bin/entangle' check app/F1.kt\n"
        )
        assertThat(wording.unanalyzed(files, "", Why.UNTRACED, emptyList(), emptyList(), work)).isEqualTo(
            "entangler: what app/F1.kt app/F2.kt app/F3.kt app/F4.kt app/F5.kt and 1 more held before this session changed them is " +
                "not known, so it is not known which of the findings in them now are from this session. This prints every finding " +
                "it has for them: '/opt/my tools/bin/entangle' check app/F1.kt app/F2.kt app/F3.kt app/F4.kt app/F5.kt app/F6.kt\n"
        )
    }

    @Test
    fun `the Stop hook lists files skipped by analyzers with reasons and build tasks`() {
        val files = listOf("/work/app/A.kt", "/work/app/B.kt").map(Path::of)
        val builders = listOf(":app:compileDebugKotlin", ":lib:compileDebugKotlin")

        assertThat(
            wording.unanalyzed(files, "nothing is built yet.", Why.SKIPPED, builders, listOf("lint"), Path.of("/work"))
        ).isEqualTo(
            "entangler: static analysis did not run here on app/A.kt app/B.kt: nothing is built yet. What the analyzers would " +
                "find is not known. These Gradle tasks build what they lack: :app:compileDebugKotlin, :lib:compileDebugKotlin. " +
                "These Gradle tasks check it: lint.\n"
        )
        assertThat(wording.unanalyzed(files.take(1), "", Why.SKIPPED, emptyList(), emptyList(), null)).isEqualTo(
            "entangler: static analysis did not run here on /work/app/A.kt. What the analyzers would find is not known. Their " +
                "Gradle tasks check it.\n"
        )
    }

    @Test
    fun `names timed-out checkouts with the timeout and shows how to check specific files`() {
        val checkouts = listOf("/work", "/else where").map(Path::of)
        val unknown = "so it is not known yet which source files this session's shell commands changed in"
        val later =
            "That is read once git answers, and what is found reaches you with a later tool call. If you changed source files " +
                "there, name each to this before you finish: '/opt/my tools/bin/entangle' check <file>...\n"

        assertThat(wording.unread(checkouts.take(1), Duration.ofSeconds(20), Path.of("/work"))).isEqualTo(
            "entangler: 1 checkout could not be read within 20 s, $unknown it, nor what the analyzers find in its changes there: .\n$later"
        )
        assertThat(wording.unread(checkouts, Duration.ofMillis(1500), null)).isEqualTo(
            "entangler: 2 checkouts could not be read within 1 s, $unknown them, nor what the analyzers find in its changes there: " +
                "/work '/else where'\n$later"
        )
    }

    @Test
    fun `names checkouts git could not inspect and shows how to check specific files`() {
        val checkouts = listOf("/work", "/else where").map(Path::of)
        val unknown = "so it is not known which source files this session's shell commands changed in"
        val later =
            "This is not said again until git has answered. If you changed source files there, name each to this before you " +
                "finish: '/opt/my tools/bin/entangle' check <file>...\n"

        assertThat(wording.unanswered(checkouts.take(1), Path.of("/work"))).isEqualTo(
            "entangler: git could not report on 1 checkout, $unknown it, nor what the analyzers find in its changes there: .\n$later"
        )
        assertThat(wording.unanswered(checkouts, null)).isEqualTo(
            "entangler: git could not report on 2 checkouts, $unknown them, nor what the analyzers find in its changes there: " +
                "/work '/else where'\n$later"
        )
    }

    @Test
    fun `during sync a Gradle command lists changed source files to check after sync`() {
        val syncing = Wirings.Syncing(Duration.ofSeconds(3), Duration.ofSeconds(40), Instant.EPOCH)
        val files = listOf("/work/app/A.kt", "/work/app/B.kt").map(Path::of)

        assertThat(wording.syncing(listOf("detekt"), syncing, files, Path.of("/work"))).isEqualTo(
            "entangler: a build file changed, and Gradle is being asked how the build is set up now. Until it answers, nothing can be " +
                "said of what detekt would find. That took 40 s the last time and has run for 3 s. This waits for it and then says in " +
                "seconds what those tasks would find in the source files this branch changes: '/opt/my tools/bin/entangle' check " +
                "app/A.kt app/B.kt\n"
        )
    }

    @Test
    fun `lists unfinished files with the command that waits for analysis`() {
        val files = (1..6).map { Path.of("/work/app/F$it.kt") }
        val waits = "Before you finish, run this, which waits for it and then prints what the analyzers find: '/opt/my tools/bin/entangle' check"

        assertThat(wording.unfinished(files.take(2), Path.of("/work"))).isEqualTo(
            "entangler: static analysis of app/F1.kt app/F2.kt is not finished, so what it finds is not known yet. " +
                "$waits app/F1.kt app/F2.kt\n"
        )
        assertThat(wording.unfinished(files, null)).isEqualTo(
            "entangler: static analysis of /work/app/F1.kt /work/app/F2.kt /work/app/F3.kt /work/app/F4.kt /work/app/F5.kt and 1 more " +
                "is not finished, so what it finds is not known yet. $waits /work/app/F1.kt /work/app/F2.kt /work/app/F3.kt /work/app/F4.kt /work/app/F5.kt /work/app/F6.kt\n"
        )
    }

    @Test
    fun `lists files that use classes no worktree built with their source sets and build tasks`() {
        val files = listOf("/work/app/A.kt", "/work/app/B.kt").map(Path::of)
        val fixtures = Unbuilt("lib", "debug test fixtures", emptyList(), ":lib:compileDebugTestFixturesKotlin", "")
        val tests = Unbuilt("tools", "unit tests", emptyList(), ":compileTestKotlin", "tools")
        val unnamed = Unbuilt("", "classes", emptyList(), null, "")

        assertThat(wording.unbuilt(files, listOf(fixtures, tests), Path.of("/work"))).isEqualTo(
            "entangler: app/A.kt app/B.kt use classes that no worktree of this repository has built: the debug test fixtures of lib, " +
                "the unit tests of tools. The analyzers that resolve types cannot check them until those are built, and the unresolved " +
                "references may not be errors in your change. These Gradle tasks build them: :lib:compileDebugTestFixturesKotlin, " +
                ":compileTestKotlin in the build at tools. The files are checked again here once they are built.\n"
        )
        assertThat(wording.unbuilt(files.take(1), listOf(unnamed), null)).isEqualTo(
            "entangler: /work/app/A.kt uses classes that no worktree of this repository has built: the classes of the root project. " +
                "The analyzers that resolve types cannot check it until those are built, and the unresolved references may not be " +
                "errors in your change. Compile them with Gradle first. The file is checked again here once they are built.\n"
        )
    }

    @Test
    fun `lists files using stale classes with the source file, declared name and compile task`() {
        val files = listOf("/work/app/A.kt", "/work/app/B.kt").map(Path::of)
        val fixtures =
            Unbuilt(
                "lib",
                "debug test fixtures",
                emptyList(),
                ":lib:compileDebugTestFixturesKotlin",
                "",
                behind = "lib/src/testFixtures/kotlin/lib/Orders.kt, which declares order",
            )
        val tests = Unbuilt("tools", "unit tests", emptyList(), ":compileTestKotlin", "tools")

        assertThat(wording.unbuilt(files.take(1), listOf(fixtures), Path.of("/work"))).isEqualTo(
            "entangler: app/A.kt uses classes that are behind their sources: the debug test fixtures of lib " +
                "(lib/src/testFixtures/kotlin/lib/Orders.kt, which declares order). The analyzers that resolve types cannot check it " +
                "until those are built, and the unresolved references may not be errors in your change. This Gradle task builds them: " +
                ":lib:compileDebugTestFixturesKotlin. The file is checked again here once they are built.\n"
        )
        assertThat(wording.unbuilt(files, listOf(fixtures, tests), Path.of("/work"))).isEqualTo(
            "entangler: app/A.kt app/B.kt use classes that no worktree of this repository has built: the unit tests of tools, and classes " +
                "that are behind their sources: the debug test fixtures of lib (lib/src/testFixtures/kotlin/lib/Orders.kt, which " +
                "declares order). The analyzers that resolve types cannot check them until those are built, and the unresolved " +
                "references may not be errors in your change. These Gradle tasks build them: :lib:compileDebugTestFixturesKotlin, " +
                ":compileTestKotlin in the build at tools. The files are checked again here once they are built.\n"
        )
    }

    @Test
    fun `lists files affected by a concurrent class rebuild with the command to recheck them`() {
        val files = listOf("/work/app/A.kt", "/work/app/B.kt").map(Path::of)

        assertThat(wording.rebuilding(files, Path.of("/work"))).isEqualTo(
            "entangler: a build was rewriting the classes app/A.kt app/B.kt compile against while the analyzers ran, so what they " +
                "find is not known yet. Do not run their Gradle tasks for this. Once the build has ended, run " +
                "'/opt/my tools/bin/entangle' check app/A.kt app/B.kt\n"
        )
        assertThat(wording.rebuilding(files.take(1), null)).startsWith(
            "entangler: a build was rewriting the classes /work/app/A.kt compiles against while the analyzers ran"
        )
    }

    @Test
    fun `lists files repeatedly outrun by changes to other inputs with the command to recheck them`() {
        val files = listOf("/work/app/A.kt", "/work/app/B.kt").map(Path::of)

        assertThat(wording.outrun(files, Path.of("/work"))).isEqualTo(
            "entangler: source files that app/A.kt app/B.kt are analyzed beside were written each time the analyzers were about to " +
                "run, so what they find is not known yet. Do not run their Gradle tasks for this. Once those files are no longer " +
                "being written, run '/opt/my tools/bin/entangle' check app/A.kt app/B.kt\n"
        )
        assertThat(wording.outrun(files.take(1), null)).startsWith("entangler: source files that /work/app/A.kt is analyzed beside were")
    }

    @Test
    fun `lists files with repeated git failures and the command to recheck them`() {
        val files = listOf("/work/app/A.kt", "/work/app/B.kt").map(Path::of)

        assertThat(wording.silent(files, Path.of("/work"))).isEqualTo(
            "entangler: git gave no answer each time the analyzers asked it what to check app/A.kt app/B.kt against, so what they " +
                "find is not known yet. Do not run their Gradle tasks for this. Run '/opt/my tools/bin/entangle' check app/A.kt app/B.kt\n"
        )
        assertThat(
            wording.silent(files.take(1), null)
        ).startsWith("entangler: git gave no answer each time the analyzers asked it what to check /work/app/A.kt against")
    }

    @Test
    fun `names checkouts with an unknown starting commit and explains what git could not determine`() {
        val checkouts = listOf("/work", "/else").map(Path::of)

        assertThat(wording.lost(checkouts, Path.of("/work"))).isEqualTo(
            "entangler: git could not tell which commit 2 checkouts were at when this session came to them, so it is not known " +
                "which source files the commits made there between then and git's first answer changed, nor what the analyzers " +
                "find in those changes: . /else\nThis is not said again. If this session committed changes to source files " +
                "there before now, name each to this before you finish: '/opt/my tools/bin/entangle' check <file>...\n"
        )
        assertThat(wording.lost(checkouts.take(1), null)).startsWith("entangler: git could not tell which commit 1 checkout was at when")
    }

    @Test
    fun `the Stop hook groups remaining findings by file relative to the session directory`() {
        val files = listOf("/work/app/A.kt", "/else/B.kt").map(Path::of)
        val left =
            listOf(
                told("app/A.kt", "Marked", 3),
                told("app/A.kt", "Marked", 5),
                Told("B.kt", files[1], Finding("lint", "NewApi", "too new", 1, 1))
            )

        assertThat(wording.remaining(left.take(1), 0, files.take(1), Path.of("/work"))).isEqualTo(
            "entangler: 1 file has static-analysis findings from this session. Fix them before you finish.\n" +
                "app/A.kt\n  3:3 detekt Marked: says so\n"
        )
        assertThat(wording.remaining(left, 2, files, Path.of("/work"))).isEqualTo(
            "entangler: 2 files have static-analysis findings from this session. Fix them before you finish.\n" +
                "app/A.kt\n  3:3 detekt Marked: says so\n  5:3 detekt Marked: says so\n/else/B.kt\n  1:1 lint NewApi: too new\n" +
                "and 2 more, which this prints among every finding it has for what it checks: '/opt/my tools/bin/entangle' check " +
                "app/A.kt /else/B.kt\n"
        )
        assertThat(wording.remaining(left.take(1), 0, files.take(1), null)).contains("\n/work/app/A.kt\n  3:3 ")
    }

    @Test
    fun `lists unchecked rules with the reason and uses the module task if sync supplied none`() {
        val rules = Unchecked("app", listOf("ListsFiles"), null)

        assertThat(wording.unchecked("lint", rules, "lint here has no lint model, so it could not check ListsFiles.")).isEqualTo(
            "entangler: lint here cannot check ListsFiles in app: lint here has no lint model, so it could not check ListsFiles. " +
                "Findings from those rules do not come from entangler while that is so. Only the module's lint task reports them.\n"
        )
        assertThat(wording.unchecked("lint", rules, null)).startsWith("entangler: lint here cannot check ListsFiles in app. Findings")
    }

    @Test
    fun `the Stop hook lists up to 20 files in the command to check for omitted findings`() {
        val files = (1..7).map { Path.of("/work/app/F$it.kt") }
        val left = listOf(told("app/F1.kt", "Marked", 3), told("app/Two Words.kt", UNFORMATTED, 1))

        assertThat(wording.remaining(left, 9, files, Path.of("/work"))).isEqualTo(
            "entangler: 7 files have static-analysis findings from this session. Fix them before you finish.\n" +
                "app/F1.kt\n  3:3 detekt Marked: says so\napp/Two Words.kt\n  1:3 detekt format: says so\n" +
                "and 9 more, which this prints among every finding it has for what it checks: '/opt/my tools/bin/entangle' check " +
                "app/F1.kt app/F2.kt app/F3.kt app/F4.kt app/F5.kt app/F6.kt app/F7.kt\n" +
                "A formatter changes more than the line shown. Run this command and do not format by hand.\n" +
                "To format: '/opt/my tools/bin/entangle' format '/work/app/Two Words.kt'\n"
        )
        assertThat(wording.remaining(left, 9, (1..25).map { Path.of("/work/app/F$it.kt") }, Path.of("/work/app"))).contains(
            " check ${(1..20).joinToString(" ") { "F$it.kt" }}\nThat names 20 of the 25 files. Name the other 5 to it the same way.\n"
        )
    }

    @Test
    fun `groups unattributed findings by file and lists each path in long check commands`() {
        val files = (1..7).map { Path.of("/work/app/F$it.kt") }
        val listed = listOf(told("app/F1.kt", "Ignored", 3))
        val said =
            "this session changed were there before it. What each file held before, read beside this session's other changes, has " +
                "them too or could not be analyzed, so each was there before or comes from a change this session made to another " +
                "file. Check them against your changes before you finish.\n"

        assertThat(wording.unplaced(listed, 0, files.take(1), Path.of("/work"))).isEqualTo(
            "entangler: static analysis cannot tell whether these findings in 1 file $said" + "app/F1.kt\n  3:3 detekt Ignored: says so\n"
        )
        assertThat(wording.unplaced(listed, 2, files.take(2), null)).isEqualTo(
            "entangler: static analysis cannot tell whether these findings in 2 files $said" +
                "/work/app/F1.kt\n  3:3 detekt Ignored: says so\n" +
                "and 2 more, which this prints among every finding it has for what it checks: '/opt/my tools/bin/entangle' check " +
                "/work/app/F1.kt /work/app/F2.kt\n"
        )
        assertThat(wording.unplaced(listed, 4, files, Path.of("/work"))).endsWith(
            "and 4 more, which this prints among every finding it has for what it checks: '/opt/my tools/bin/entangle' check app/F1.kt app/F2.kt app/F3.kt app/F4.kt app/F5.kt app/F6.kt app/F7.kt\n"
        )
    }

    @Test
    fun `groups findings by file and labels them unowned when the editing session is unknown`() {
        val files = (1..7).map { Path.of("/work/app/F$it.kt") }
        val listed = listOf(told("app/F1.kt", "Ignored", 3))
        val shares = "changed in a checkout this session shares with another session, and static analysis cannot tell which session changed"
        val counted = "These findings are in what changed and are counted as no session's. Check them against your changes before you finish.\n"

        assertThat(wording.shared(listed, 0, files.take(1), Path.of("/work"))).isEqualTo(
            "entangler: 1 file $shares it: no session edited it with a tool, and the shell commands of more than one session ran " +
                "there when it changed, or of none. $counted" + "app/F1.kt\n  3:3 detekt Ignored: says so\n"
        )
        assertThat(wording.shared(listed, 2, files.take(2), null)).isEqualTo(
            "entangler: 2 files $shares each: no session edited each with a tool, and the shell commands of more than one session " +
                "ran there when each changed, or of none. $counted" +
                "/work/app/F1.kt\n  3:3 detekt Ignored: says so\n" +
                "and 2 more, which this prints among every finding it has for what it checks: '/opt/my tools/bin/entangle' check " +
                "/work/app/F1.kt /work/app/F2.kt\n"
        )
        assertThat(wording.shared(listed, 4, files, Path.of("/work"))).endsWith(
            "and 4 more, which this prints among every finding it has for what it checks: '/opt/my tools/bin/entangle' check app/F1.kt app/F2.kt app/F3.kt app/F4.kt app/F5.kt app/F6.kt app/F7.kt\n"
        )
    }

    @Test
    fun `lists each unformatted file once in the format command and quotes paths the shell would split`() {
        val findings =
            listOf(told("app/Two Words.kt", UNFORMATTED, 1), told("app/Two Words.kt", UNFORMATTED, 2), told("app/It's.kt", UNFORMATTED, 1)) +
                told("app/Plain.kt", UNFORMATTED, 1) + told("app/Marked.kt", "Marked", 1)

        val said = wording.introduced(findings, 0)

        assertThat(said).endsWith(
            "A formatter changes more than the line shown. Run this command and do not format by hand.\n" +
                "To format: '/opt/my tools/bin/entangle' format '/work/app/Two Words.kt' '/work/app/It'\\''s.kt' /work/app/Plain.kt\n"
        )
    }

    @Test
    fun `lists findings without a command`() {
        assertThat(wording.introduced(listOf(told("app/A.kt", "Marked", 1)), 0)).doesNotContain("To format")
    }

    @Test
    fun `uses singular or plural wording for unnecessary tasks`() {
        assertThat(wording.notNeeded(listOf("detekt"), 1))
            .startsWith("entangler: detekt in that command repeats analyzers that found no problems in the 1 source file this branch changes.")
        assertThat(wording.notNeeded(listOf("detekt"), 1)).contains("Leave it out of later commands.")
        assertThat(wording.notNeeded(listOf("detekt", "lint"), 4))
            .startsWith("entangler: detekt, lint in that command repeat analyzers that found no problems in the 4 source files")
        assertThat(wording.notNeeded(listOf("detekt", "lint"), 4)).endsWith(
            "Leave them out of later commands. To check for yourself in seconds: '/opt/my tools/bin/entangle' check " +
                "<file or directory>... $GATE\n"
        )
    }

    @Test
    fun `includes Gradle task names with their analyzers' findings`() {
        val said = wording.found(listOf("detekt", "lint"), listOf(told("app/A.kt", "Marked", 4)), 0)

        assertThat(said).startsWith("entangler: the analyzers behind detekt, lint report these problems in the source files")
        assertThat(said).endsWith("app/A.kt\n  4:3 detekt Marked: says so\n")
    }

    @Test
    fun `lists tasks covered by analyzers and stays silent if there are none`() {
        assertThat(wording.standing(emptyList(), emptyList(), emptyList())).isNull()
        val excepted = wording.standing(listOf("detekt", "lint"), listOf("Compiler errors are told too."), listOf(LintStandIn.exception))
        assertThat(excepted).startsWith("entangler: the analyzers behind the Gradle tasks detekt, lint check each source file")
        assertThat(excepted).contains(
            "by name. Compiler errors are told too. One exception: " +
                "lint here reads Kotlin files, a module's own build scripts and its XML resources, such as layouts, drawables and " +
                "strings.xml. After changing Java, an Android manifest or a resource file that is not XML, such as an image, run its task."
        )
        assertThat(wording.standing(listOf("detekt"), emptyList(), emptyList())).endsWith(
            "Their findings on your changes reach you with a later tool call or before you finish. Do not run those tasks through " +
                "Gradle, not even as a last check, nor an umbrella task that includes them, such as check or build: they repeat " +
                "these analyzers and take minutes. Run the tasks you do need by name. To verify in seconds: " +
                "'/opt/my tools/bin/entangle' check <file or directory>... " +
                "${GATE.replace(" format ", " '/opt/my tools/bin/entangle' format ")}\n"
        )
        assertThat(wording.standing(listOf("detekt"), emptyList(), emptyList())).doesNotContain("lint")
    }
}
