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

package com.toasttab.entangler.guidance

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.toasttab.entangler.FAILING_GRADLE
import com.toasttab.entangler.SPANS
import com.toasttab.entangler.Settings
import com.toasttab.entangler.USER_HOME
import com.toasttab.entangler.Unwatched
import com.toasttab.entangler.builtIn
import com.toasttab.entangler.corrupt
import com.toasttab.entangler.gitAt
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.workspace.UNREAD_HEAD
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class GuidanceLookTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    fun `checks changed files in batches and picks up the rest on the next pass`() {
        sync()
        hook("SessionStart")
        repeat(45) { synced.main.resolve("app/src/Many$it.kt").writeText(MARKED) }

        hook("PostToolUse", SHELL)
        looked()
        hook("Stop")
        settle()
        val stopped = holding(hook("Stop"))

        assertThat(guidance.left("s")).hasSize(45)
        assertThat(stopped).startsWith(
            "entangler: 45 files have static-analysis findings from this session. Fix them before you finish.\napp/src/Many"
        )
        assertThat(lines(stopped!!)).hasSize(15)
        assertThat(stopped).contains(
            "\nand 30 more, which this prints among every finding it has for what it checks: ${home.launcher} check " +
                "app/src/Many0.kt app/src/Many1.kt app/src/Many10.kt "
        )
        assertThat(stopped).endsWith(" app/src/Many26.kt\nThat names 20 of the 45 files. Name the other 25 to it the same way.\n")
    }

    @Test
    fun `processes files committed by a shell command in batches`() {
        sync()
        hook("SessionStart")
        repeat(45) { synced.main.resolve("app/src/Many$it.kt").writeText(MARKED) }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "many")

        hook("PostToolUse", SHELL)
        looked()
        hook("Stop")
        settle()
        val stopped = holding(hook("Stop"))

        assertThat(guidance.left("s")).hasSize(45)
        assertThat(stopped).startsWith(
            "entangler: 45 files have static-analysis findings from this session. Fix them before you finish.\napp/src/Many"
        )
        assertThat(lines(stopped!!)).hasSize(15)
        assertThat(stopped).contains(
            "\nand 30 more, which this prints among every finding it has for what it checks: ${home.launcher} check " +
                "app/src/Many0.kt app/src/Many1.kt app/src/Many10.kt "
        )
        assertThat(stopped).endsWith(" app/src/Many26.kt\nThat names 20 of the 45 files. Name the other 25 to it the same way.\n")
    }

    @Test
    fun `matches shell changes to edits made through a checkout symlink`() {
        sync()
        val linked = Files.createSymbolicLink(synced.base.resolve("link"), synced.main).resolve(SOURCE)
        val edit = ""","tool_name":"Edit","tool_input":{"file_path":"$linked","old_string":"a","new_string":"b"}"""
        hook("PreToolUse", edit)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", edit)
        synced.main.resolve(SOURCE).writeText(LONGER)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(lines(reason)).containsExactly(3, 4)
    }

    @Test
    fun `tracks edits when git cannot read the committed file and reports the missing baseline once at Stop`() {
        sync()
        corrupt(synced.main, BEFORE)
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", EDIT)
        settle()
        val first = holding(hook("Stop"))
        val second = hook("Stop")

        assertThat(first).isEqualTo(untraced(SOURCE))
        assertThat(guidance.left("s")).isEmpty()
        assertThat(second).isEqualTo(NOTHING)
    }

    @Test
    fun `reports a git failure once at turn end and repeats it only after a successful scan`() {
        sync()
        hook("SessionStart")
        silence()
        glance()
        val first = holding(hook("Stop"))
        val entry = events.file.readLines().last()
        val again = hook("Stop")
        answer()
        glance()
        val answered = hook("Stop")
        silence()
        glance()
        val later = holding(hook("Stop"))

        assertThat(first).isEqualTo(unanswered())
        assertThat(entry).contains(""""hold":["unanswered"]""")
        assertThat(entry).contains(""""unread":1""")
        assertThat(again).isEqualTo(NOTHING)
        assertThat(answered).isEqualTo(NOTHING)
        assertThat(later).isEqualTo(unanswered())
    }

    @Test
    fun `finds shell commits once git responds even if git was unavailable at session start`() {
        sync()
        heading = { UNREAD_HEAD }
        time = Instant.now().plusSeconds(60)
        hook("SessionStart")
        time = null
        synced.main.resolve(SOURCE).writeText(AFTER)
        gitAt(synced.main, Instant.now().plusSeconds(120).epochSecond, listOf("commit", "--quiet", "-am", "later"))

        hook("PostToolUse", SHELL)
        looked()
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).doesNotContain("could not report")
    }

    @Test
    fun `reports an unrecoverable gap in the reflog once after git recovers and finds later commits`() {
        sync()
        heading = { UNREAD_HEAD }
        time = Instant.now().minusSeconds(60)
        hook("SessionStart")
        time = null
        synced.main.resolve(SOURCE).writeText(AFTER)
        synced.git("commit", "--quiet", "-am", "later")

        glance()
        glance()
        val first = holding(hook("Stop"))
        val entry = events.file.readLines().last()
        val again = hook("Stop")
        glance()
        val answered = hook("Stop")
        synced.main.resolve(SOURCE).writeText(AFTER + "val more = other!!\n")
        synced.git("commit", "--quiet", "-am", "later")
        glance()
        val later = held()

        assertThat(first).isEqualTo(lost())
        assertThat(entry).contains(""""hold":["lost"]""")
        assertThat(listOf(again, answered)).containsExactly(NOTHING, NOTHING)
        assertThat(later).contains("5:1 detekt Marked")
        assertThat(later).doesNotContain("could not report")
    }

    @Test
    fun `a git failure on the second turn-end attempt is reported once in the next reply`() {
        sync()
        hook("SessionStart")
        silence()
        glance()

        val ended = hook("Stop", ENDING_AGAIN)
        val entry = events.file.readLines().last()
        val prompted = said(hook("UserPromptSubmit"))

        assertThat(ended).isEqualTo(NOTHING)
        assertThat(entry).contains(""""carried":["unanswered"]""")
        assertThat(prompted).isEqualTo(unanswered())
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `a second stop defers the unknown commit history warning to the next reply which reports it once`() {
        sync()
        heading = { UNREAD_HEAD }
        time = Instant.now().minusSeconds(60)
        hook("SessionStart")
        time = null
        synced.git("commit", "--quiet", "--allow-empty", "-m", "later")
        glance()

        val ended = hook("Stop", ENDING_AGAIN)
        val entry = events.file.readLines().last()
        val prompted = said(hook("UserPromptSubmit"))
        val told = events.file.readLines().last()

        assertThat(ended).isEqualTo(NOTHING)
        assertThat(entry).contains(""""carried":["lost"]""")
        assertThat(prompted).isEqualTo(lost())
        assertThat(told).contains(""""notices":["lost"]""")
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `skips git warnings at turn end during an unfinished merge`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(".git/MERGE_HEAD").writeText("0".repeat(40) + "\n")
        glance()

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `uses the committed version when a file was too large to read before the edit`() {
        sync()
        synced.main.resolve(SOURCE).writeText(BEFORE + "// filler\n".repeat(120_000))
        synced.git("commit", "--quiet", "-am", "large")

        hook("PreToolUse", EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `the session owns files added by shell commands even with timestamps before the first scan`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)
        Files.setLastModifiedTime(synced.main.resolve(OTHER), FileTime.from(Instant.parse("2020-01-01T00:00:00Z")))
        hook("PostToolUse", SHELL)
        looked()

        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `the session owns an initially dirty file if a shell command changes its timestamp even backward`() {
        sync()
        synced.main.resolve(SOURCE).writeText("$BEFORE// more\n")
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(SOURCE).writeText(AFTER)
        Files.setLastModifiedTime(synced.main.resolve(SOURCE), FileTime.from(Instant.parse("2020-01-01T00:00:00Z")))
        hook("PostToolUse", SHELL)
        looked()

        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `counts only findings added by the session's shell command when the file had uncommitted findings`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, asserted(4)))
    }

    @Test
    fun `a missed pre-edit event still excludes findings from uncommitted changes present at session start`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        Files.setLastModifiedTime(synced.main.resolve(SOURCE), FileTime.from(Instant.parse("2020-01-01T00:00:00Z")))
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(LONGER)

        hook("PostToolUse", EDIT)

        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, asserted(4)))
    }

    @Test
    fun `tracks an oversized file with an unknown baseline if the pre-edit event was missed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER + "// padding\n".repeat(100_000))
        Files.setLastModifiedTime(synced.main.resolve(SOURCE), FileTime.from(Instant.parse("2020-01-01T00:00:00Z")))
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(LONGER)

        hook("PostToolUse", EDIT)
        settle()
        val first = holding(hook("Stop"))

        assertThat(first).isEqualTo(untraced(SOURCE))
        assertThat(guidance.left("s")).isEmpty()
    }

    @Test
    fun `the Stop hook reports the missing baseline once if git could not read the initial checkout status`() {
        sync()
        entering = { error("git cannot report on it") }
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()

        val first = holding(hook("Stop"))
        val second = hook("Stop")

        assertThat(first).isEqualTo(untraced(SOURCE))
        assertThat(guidance.left("s")).isEmpty()
        assertThat(second).isEqualTo(NOTHING)
    }

    @Test
    @Timeout(60)
    fun `shell commands wait for the initial scan of checkout changes`() {
        sync()
        val reading = CountDownLatch(1)
        val gate = CountDownLatch(1)
        entering = {
            reading.countDown()
            gate.await()
        }
        hook("SessionStart")
        val started = CompletableFuture.supplyAsync { hook("PreToolUse", SHELL) }
        reading.await()
        val kept = !started.isDone
        gate.countDown()
        started.join()
        synced.main.resolve(OTHER).writeText(MARKED)
        Files.setLastModifiedTime(synced.main.resolve(OTHER), FileTime.from(Instant.parse("2020-01-01T00:00:00Z")))
        hook("PostToolUse", SHELL)
        looked()

        assertThat(kept).isTrue()
        assertThat(holding(hook("Stop"))).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `ignores changes already present when the session entered the checkout`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("SessionStart")

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `the session owns edits between checkout discovery and the first scan but lacks a baseline`() {
        sync()
        synced.main.resolve(OTHER).writeText(MARKED)
        time = Files.getLastModifiedTime(synced.main.resolve(OTHER)).toInstant() - Duration.ofMinutes(1)
        hook("SessionStart")

        hook("PostToolUse", SHELL)
        looked()

        assertThat(holding(hook("Stop"))).isEqualTo(untraced(OTHER))
        assertThat(guidance.left("s")).isEmpty()
    }

    @Test
    fun `logs the time each event arrived`() {
        val arrived = Instant.parse("2026-01-01T00:00:00Z")
        time = arrived

        hook("SessionStart")

        assertThat(events.file.readLines().single()).contains("\"at\":${arrived.toEpochMilli()},")
    }

    @Test
    fun `reports a shell edit once as part of the session`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", SHELL)
        val reason = held()
        settle()

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `tracks layouts written by the session's shell but ignores images`() {
        sync()
        hook("SessionStart")
        listOf(LAYOUT, IMAGE).forEach { synced.main.resolve(it).parent.createDirectories() }
        synced.main.resolve(LAYOUT).writeText(MARKED_LAYOUT)
        synced.main.resolve(IMAGE).writeText(MARKED_LAYOUT)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(reason).contains("$LAYOUT\n  2:1 detekt Marked")
        assertThat(reason).doesNotContain(IMAGE)
    }

    @Test
    fun `skips feedback when a shell command restores the original file`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(BEFORE)

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `stops planning a file once it detects that a shell command reverted it`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        val told = hook("UserPromptSubmit")
        val planned = marked.plans.size
        synced.main.resolve(SOURCE).writeText(BEFORE)

        hook("PostToolUse", SHELL)
        looked()

        assertThat(told).contains("3:1 detekt Marked")
        assertThat(marked.plans.drop(planned).map { it.first }).doesNotContain(synced.main.resolve(SOURCE))
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    @Timeout(60)
    fun `a scan started before an edit picks up a later rewrite with the same timestamp as the edit`() {
        sync()
        hook("SessionStart")
        val begun = CountDownLatch(1)
        val gate = CountDownLatch(1)
        reading = {
            begun.countDown()
            gate.await()
        }
        hook("PostToolUse", SHELL)
        begun.await()
        val file = synced.main.resolve(OTHER)
        file.writeText(CLEAN)
        val stamped = Files.getLastModifiedTime(file)
        hook("PostToolUse", CALLER_EDIT)
        file.writeText(MARKED)
        Files.setLastModifiedTime(file, stamped)

        gate.countDown()
        looked()

        assertThat(hook("UserPromptSubmit")).contains("2:1 detekt Marked")
    }

    @Test
    fun `a shell edit with an earlier timestamp puts a reverted file back in the session`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(BEFORE)
        hook("PostToolUse", SHELL)
        looked()
        val given = hook("Stop")
        synced.main.resolve(SOURCE).writeText(AFTER)
        Files.setLastModifiedTime(synced.main.resolve(SOURCE), FileTime.from(Instant.parse("2020-01-01T00:00:00Z")))

        hook("PostToolUse", SHELL)
        looked()

        assertThat(given).isEqualTo(NOTHING)
        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `the next shell command waits for the previous edit to be checked and gets its findings`() {
        val patient =
            Guidance(
                SPANS,
                Worktrees(SPANS, Unwatched, USER_HOME),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "120000")),
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                steady,
                ticks,
                failed,
            )
        sync()
        hook("SessionStart", guidance = patient)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, guidance = patient)

        val told = hook("PreToolUse", SHELL, guidance = patient)

        assertThat(said(told)).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    @Timeout(60)
    fun `skips findings for files deleted before reporting`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val gate = CountDownLatch(1)
        marked.gate = gate
        val edited = hook("PostToolUse", EDIT)
        marked.waiting.acquire()
        synced.main.resolve(SOURCE).deleteExisting()
        gate.countDown()
        settle()

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `skips reporting results if the file changed after analysis`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(BEFORE)

        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
    }

    @Test
    fun `hides existing findings after a shell command changes a file`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", SHELL)
        val reason = held()

        assertThat(reason).contains("3:1 detekt Marked")
        assertThat(reason).doesNotContain("2:1 detekt Marked")
    }

    @Test
    fun `ignores files another session edited while a shell command ran`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT, session = "other")

        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("3:1 detekt Marked")
    }

    @Test
    fun `a later shell command in the same checkout does not report another session's shell edit`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL, session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, session = "other")
        guidance.settle("other")

        hook("PreToolUse", SHELL)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `keeps scanning at turn end until no more shell edits turn up, regardless of file count`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        (1..84).forEach { synced.main.resolve("app/src/F${it.toString().padStart(2, '0')}.kt").writeText(CLEAN) }
        synced.main.resolve("app/src/F85.kt").writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()

        val held = holding(hook("Stop"))
        val entry = events.file.readLines().last()

        assertWithMessage(entry).that(held).startsWith(naming("app/src/F85.kt", asserted(2)))
        assertWithMessage(entry).that(guidance.left("s").map { "${it.relPath} ${it.finding.line}" }).containsExactly("app/src/F85.kt 2")
    }

    @Test
    fun `assigns local shell edits to the session even when the command names a path in another checkout`() {
        sync()
        val there = linked().root
        val naming = shell("python3 rewrite.py $there/notes.txt")
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", naming, session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", naming, session = "other")
        guidance.settle("other")

        hook("PreToolUse", SHELL)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("$OTHER\n  2:1 detekt Marked")
    }

    @Test
    fun `an edit during two sessions' shell commands stays unowned and each session sees its findings once`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL)
        hook("PreToolUse", SHELL, session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()
        hook("PostToolUse", SHELL, session = "other")
        guidance.settle("other")
        settle()

        val mine = holding(hook("Stop"))
        val entry = events.file.readLines().last()
        val theirs = holding(hook("Stop", session = "other"))

        assertThat(mine).isEqualTo(shared(OTHER, asserted(2)))
        assertThat(entry).contains(""""hold":["unplaced"]""")
        assertThat(theirs).isEqualTo(shared(OTHER, asserted(2)))
        assertThat(guidance.left("s")).isEmpty()
        assertThat(guidance.left("other")).isEmpty()
        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(hook("Stop", session = "other")).isEqualTo(NOTHING)
    }

    @Test
    fun `withholds findings from unowned files throughout the turn`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL)
        hook("PreToolUse", SHELL, session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `a tool edit keeps the file with its session through a change during both sessions' shell commands`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", EDIT)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        hook("PreToolUse", SHELL)
        hook("PreToolUse", SHELL, session = "other")
        synced.main.resolve(SOURCE).writeText(LONGER)
        hook("PostToolUse", SHELL)
        looked()
        hook("PostToolUse", SHELL, session = "other")
        guidance.settle("other")
        settle()

        assertThat(held()).isEqualTo("$SOURCE\n  ${asserted(3)}\n  ${asserted(4)}\n")
        assertThat(hook("Stop", session = "other")).isEqualTo(NOTHING)
    }

    @Test
    fun `an edit outside shell commands belongs to neither session sharing the checkout`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")
        guidance.settle("other")
        hook("PreToolUse", SHELL)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SEARCH)
        looked()
        hook("PostToolUse", SEARCH, session = "other")
        guidance.settle("other")
        settle()

        assertThat(holding(hook("Stop"))).isEqualTo(shared(OTHER, asserted(2)))
        assertThat(holding(hook("Stop", session = "other"))).isEqualTo(shared(OTHER, asserted(2)))
        assertThat(guidance.left("s")).isEmpty()
    }

    @Test
    fun `only the session whose shell command edited the file gets the report in a shared checkout`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PostToolUse", SHELL)
        val reason = held()
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("Stop", session = "other")).isEqualTo(NOTHING)
    }

    @Test
    fun `the first session to find an edit owns it if no shell command was running`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        synced.main.resolve(OTHER).writeText(MARKED)

        hook("PreToolUse", SHELL)
        hook("PostToolUse", SHELL)
        val reason = held()
        hook("PreToolUse", SHELL, session = "other")
        hook("PostToolUse", SHELL, session = "other")

        assertThat(reason).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("Stop", session = "other")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports Gradle configuration errors once after the session changes the build`() {
        sync()
        hook("SessionStart")
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve(SOURCE).writeText(AFTER)

        hook("PostToolUse", EDIT)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val told = hook("PostToolUse", SEARCH)

        assertThat(told).contains("Gradle cannot configure this build as the checkout is now")
        assertThat(told).contains("> Not allowed here")
        assertThat(hook("PostToolUse", SEARCH)).doesNotContain("Gradle cannot configure")
    }

    @Test
    fun `saves Gradle configuration errors for the next reply when the turn cannot end`() {
        sync()
        hook("SessionStart")
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        synced.main.resolve("app/build.gradle").writeText("// not allowed\n")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        settle()

        val held = holding(hook("Stop"))
        val told = hook("PostToolUse", SEARCH)

        assertThat(held).contains(naming(SOURCE, asserted(3)))
        assertThat(told).contains("Gradle cannot configure this build as the checkout is now")
    }

    @Test
    fun `the next editor inherits findings for a file changed by a shell command`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        looked()

        hook("PostToolUse", EDIT, session = "other")

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        assertThat(held("other")).contains("3:1 detekt Marked")
    }

    @Test
    fun `plans all files from one scan together and reads shared data once per scan`() {
        sync()
        hook("SessionStart")
        val files = (1..20).map { synced.main.resolve("app/src/File$it.kt") }
        files.forEach { it.writeText(CLEAN) }
        marked.reads.set(0)

        hook("PostToolUse", SHELL)
        looked()
        val once = marked.reads.get()
        val first = marked.spans.toList()
        marked.spans.clear()
        files.forEach { it.writeText(MARKED) }
        hook("PostToolUse", SHELL)
        looked()

        assertThat(marked.plans.map { it.first }.distinct()).containsExactlyElementsIn(files)
        assertThat(once).isEqualTo(1)
        assertThat(marked.reads.get()).isEqualTo(2)
        assertThat(first).hasSize(20)
        assertThat(marked.spans).hasSize(20)
        assertThat((first + marked.spans).distinct().map { it?.open }).containsExactly(false, false)
    }

    @Test
    fun `a shell edit makes an Android manifest part of the session and its findings block the turn`() {
        val manifest = "app/src/main/AndroidManifest.xml"
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(manifest).also { it.parent.createDirectories() }.writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()

        assertThat(holding(hook("Stop"))).isEqualTo(naming(manifest, asserted(2)))
    }
}
