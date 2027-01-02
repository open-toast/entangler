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
import com.toasttab.entangler.SPANS
import com.toasttab.entangler.USER_HOME
import com.toasttab.entangler.Unwatched
import com.toasttab.entangler.analyzer.api.int
import com.toasttab.entangler.analyzer.api.list
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.builtIn
import com.toasttab.entangler.harness.HookPayload
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.createParentDirectories
import kotlin.io.path.readLines
import kotlin.io.path.writeText

internal class GuidanceFindingsTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    fun `reports existing findings when the analyzer says the build checks the whole changed file`() {
        sync()
        marked.whole = true
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)

        val reason = held()

        assertThat(reason).contains("2:1 detekt Marked")
        assertThat(reason).contains("3:1 detekt Marked")
    }

    @Test
    fun `hides existing typed findings while the file is the session's only change`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")

        synced.main.resolve(OTHER).writeText("$CALLER\n")
        hook("PostToolUse", CALLER_EDIT)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `the Stop hook reports a preexisting typed finding in a second changed file once as unattributed`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")
        synced.main.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", EDIT)

        synced.main.resolve(OTHER).writeText("$CALLER\n")
        val edit = hook("PostToolUse", CALLER_EDIT)
        settle()
        val prompt = hook("UserPromptSubmit")
        val first = holding(hook("Stop"))
        val recorded = events.file.readLines().last()
        val second = hook("Stop")

        assertThat(edit + prompt).doesNotContain("Ignored")
        assertThat(first).isEqualTo(unplaced(1, OTHER, "3:1 detekt-tr Ignored: ignores what the call returns"))
        assertThat(guidance.left("s")).isEmpty()
        assertThat(recorded).contains(""""unresolved":0""")
        assertThat(recorded).contains(""""hold":["unplaced"]""")
        assertThat(second).isEqualTo(NOTHING)
    }

    @Test
    fun `attributes a typed finding introduced by the second file's edit to the session`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")
        synced.main.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", EDIT)

        synced.main.resolve(OTHER).writeText(CALLER.replace("ignored()\n", "ignored()\n        ignored()\n"))
        hook("PostToolUse", CALLER_EDIT)
        settle()

        assertThat(holding(hook("Stop"))).startsWith(
            naming(OTHER, "4:1 detekt-tr Ignored: ignores what the call returns") +
                unplaced(1, OTHER, "3:1 detekt-tr Ignored: ignores what the call returns")
        )
    }

    @Test
    fun `reports a typed finding as unattributed when a later edit to another file triggers it`() {
        typed.on = true
        typed.beside = synced.main.resolve(OTHER)
        sync()
        synced.main.resolve(OTHER).writeText("// lenient\n")
        synced.main.resolve(SOURCE).writeText(IGNORING)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "lenient")
        synced.main.resolve(SOURCE).writeText("$IGNORING\n")
        hook("PostToolUse", EDIT)
        settle()
        val alone = hook("Stop")

        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        val first = holding(hook("Stop"))
        val again = hook("Stop")

        assertThat(alone).isEqualTo(NOTHING)
        assertThat(first).isEqualTo(unplaced(1, SOURCE, "3:1 detekt-tr Ignored: ignores what the call returns"))
        assertThat(again).isEqualTo(NOTHING)
    }

    @Test
    fun `leaves typed findings unattributed if the original file fails to compile with another session edit`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER.replace("ignored()\n", "ignored()\n        mistyped()\n"))
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "mistyped")
        synced.main.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", EDIT)

        synced.main.resolve(OTHER).writeText(CALLER)
        hook("PostToolUse", CALLER_EDIT)
        settle()

        assertThat(holding(hook("Stop"))).isEqualTo(unplaced(1, OTHER, "3:1 detekt-tr Ignored: ignores what the call returns"))
    }

    @Test
    fun `after a nonblocking Stop, the next reply the agent reads reports unattributed findings once`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")
        synced.main.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", EDIT)
        synced.main.resolve(OTHER).writeText("$CALLER\n")
        hook("PostToolUse", CALLER_EDIT)
        settle()

        val ended = hook("Stop", ENDING_AGAIN)
        val recorded = events.file.readLines().last()
        val next = said(hook("UserPromptSubmit"))
        val later = hook("UserPromptSubmit") + hook("Stop")

        assertThat(ended).isEqualTo(NOTHING)
        assertThat(recorded).contains(""""carried":["unplaced"]""")
        assertThat(next).endsWith("\n" + unplaced(1, OTHER, "3:1 detekt-tr Ignored: ignores what the call returns"))
        assertThat(later).isEqualTo(NOTHING + NOTHING)
    }

    @Test
    fun `repeats unattributed findings after an unread reply`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")
        synced.main.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", EDIT)
        synced.main.resolve(OTHER).writeText("$CALLER\n")
        hook("PostToolUse", CALLER_EDIT)
        settle()
        glance()

        hook("Stop", guidance = late(Duration.ofMinutes(2)))
        val unsent = events.file.readLines().last()

        assertThat(unsent).contains(""""unsent":true""")
        assertThat(holding(hook("Stop"))).isEqualTo(unplaced(1, OTHER, "3:1 detekt-tr Ignored: ignores what the call returns"))
    }

    @Test
    fun `omits existing typed findings when the session's other edit is in another checkout`() {
        typed.on = true
        sync()
        synced.main.resolve(OTHER).writeText(CALLER)
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "caller")
        val there = linked().root
        there.resolve(SOURCE).writeText(CLEAN)
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"${there.resolve(SOURCE)}","old_string":"a","new_string":"b"}""")

        synced.main.resolve(OTHER).writeText("$CALLER\n")
        hook("PostToolUse", CALLER_EDIT)
        settle()

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `reanalyzes a file when the session changes another file its analysis reads`() {
        typed.on = true
        typed.beside = synced.main.resolve(OTHER)
        sync()
        synced.main.resolve(OTHER).writeText("// lenient\n")
        synced.main.resolve(SOURCE).writeText(CALLER)
        hook("PostToolUse", EDIT)
        settle()

        synced.main.resolve(OTHER).writeText(CLEAN)
        val edit = hook("PostToolUse", CALLER_EDIT)
        settle()

        assertThat(edit + hook("UserPromptSubmit")).contains("3:1 detekt-tr Ignored")
    }

    @Test
    fun `records but hides type findings from combining one file's old contents with another's external edit`() {
        typed.on = true
        typed.beside = synced.main.resolve(OTHER)
        synced.main.resolve(OTHER).writeText("// lenient\n")
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "lenient")
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(CALLER)
        hook("PostToolUse", EDIT)
        settle()
        synced.main.resolve(SOURCE).writeText(BEFORE)
        synced.main.resolve(OTHER).writeText(CLEAN)
        synced.main.resolve(ELSEWHERE).createParentDirectories().writeText(CLEAN)

        val edited = hook("PostToolUse", ELSEWHERE_EDIT)
        settle()
        val searched = hook("PostToolUse", SEARCH)
        settle()
        val later = hook("PostToolUse", SEARCH)
        val ended = hook("Stop")
        val logged = Regex(""""file":"$SOURCE","analyzer":"detekt-tr","outcome":"OK","micros":\d+,"cached":(true|false),"findings":(\d+)""")
        val recorded = events.file.readLines().mapNotNull { logged.find(it)?.groupValues?.last() }

        assertThat(listOf(edited, searched, later, ended)).containsExactly(NOTHING, NOTHING, NOTHING, NOTHING)
        assertThat(recorded).containsExactly("0", "1", "0").inOrder()
    }

    @Test
    fun `defers excess findings to the next reply`() {
        sync()
        synced.main.resolve(SOURCE).writeText(TWENTY)
        val gate = CountDownLatch(1)
        marked.gate = gate
        hook("PostToolUse", EDIT)
        gate.countDown()
        settle()

        val first = said(hook("UserPromptSubmit"))
        val second = said(hook("UserPromptSubmit"))

        assertThat(lines(first)).containsExactlyElementsIn(2..16).inOrder()
        assertThat(first).contains("and 5 more\n")
        assertThat(lines(second)).containsExactlyElementsIn(17..21).inOrder()
        assertThat(second).doesNotContain("more")
    }

    @Test
    fun `a blocked Stop lists the findings that blocked it and marks them reported`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()

        val held = holding(hook("Stop"))
        val entry = events.file.readLines().last()
        val next = hook("UserPromptSubmit")

        assertThat(held).isEqualTo(naming(OTHER, asserted(2)))
        assertThat(entry).contains(""""told":[{"file":"$OTHER","analyzer":"detekt","rule":"Marked","line":2}]""")
        assertThat(next).isEqualTo(NOTHING)
    }

    @Test
    fun `at the reply limit, Stop counts extra findings from check and marks only shown findings as reported`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(TWENTY)
        hook("PostToolUse", SHELL)
        looked()

        val held = holding(hook("Stop"))!!
        val again = holding(hook("Stop", ENDING_AGAIN))
        val next = said(hook("UserPromptSubmit"))

        assertThat(held).isEqualTo(
            naming(SOURCE, *(2..16).map(::asserted).toTypedArray()) +
                "and 5 more, which this prints among every finding it has for what it checks: ${home.launcher} check $SOURCE\n"
        )
        assertThat(again).isNull()
        assertThat(lines(next)).containsExactlyElementsIn(17..21).inOrder()
    }

    @Test
    fun `the Stop hook sorts findings by line within a file across analyzers`() {
        sync()
        hook("SessionStart")
        typed.on = true
        synced.main.resolve(SOURCE).writeText("class A {\n    fun use() {\n        ignored()\n    }\n\n    val new = other!!\n}\n")
        hook("PostToolUse", SHELL)
        looked()

        assertThat(holding(hook("Stop"))).isEqualTo(naming(SOURCE, "3:1 detekt-tr Ignored: ignores what the call returns", asserted(6)))
    }

    @Test
    fun `the Stop hook sorts files by path, counts omitted findings and sends unseen ones in the next reply`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()
        synced.main.resolve(SOURCE).writeText(TWENTY)
        val earlier = said(hook("PostToolUse", SHELL))
        looked()

        val held = holding(hook("Stop"))!!
        val told = parseObject(events.file.readLines().last())!!.list("told").size
        val next = said(hook("UserPromptSubmit"))

        assertThat(held).isEqualTo(
            "entangler: 2 files have static-analysis findings from this session. Fix them before you finish.\n$SOURCE\n" +
                (2..16).joinToString("") { "  ${asserted(it)}\n" } +
                "and 6 more, which this prints among every finding it has for what it checks: ${home.launcher} check $SOURCE $OTHER\n"
        )
        assertThat(told).isEqualTo(15)
        assertThat(earlier).contains("$OTHER\n  ${asserted(2)}\n")
        assertThat(lines(next)).containsExactlyElementsIn(17..21).inOrder()
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `repeats a finding in the next reply if the hook timed out`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()
        val readings = AtomicInteger()
        val slow =
            Guidance(
                SPANS,
                Worktrees(SPANS, Unwatched, USER_HOME),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                settings,
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                { steady() + if (readings.incrementAndGet() > 2) Duration.ofSeconds(6) else Duration.ZERO },
                ticks,
                failed,
            )

        val late = said(hook("PostToolUse", SEARCH, guidance = slow))
        val entry = events.file.readLines().last()
        val next = hook("PostToolUse", SEARCH)

        assertThat(late).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(entry).contains(""""unsent":true""")
        assertThat(entry).contains(""""told":[]""")
        assertThat(next).isNotEqualTo(NOTHING)
        assertThat(said(next)).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
    }

    @Test
    fun `repeats a deferred warning from the second Stop if the reply carrying it times out`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText("class A { unparsed }\n")
        hook("PostToolUse", EDIT)
        settle()
        hook("Stop", ENDING_AGAIN)
        val readings = AtomicInteger()
        val slow =
            Guidance(
                SPANS,
                Worktrees(SPANS, Unwatched, USER_HOME),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                settings,
                stats,
                home.launcher,
                Duration.ofHours(1),
                clock,
                stamps,
                read,
                { steady() + if (readings.incrementAndGet() > 2) Duration.ofSeconds(6) else Duration.ZERO },
                ticks,
                failed,
            )

        val late = said(hook("PostToolUse", SEARCH, guidance = slow))
        val entry = events.file.readLines().last()
        val next = said(hook("PostToolUse", SEARCH))

        assertThat(entry).contains(""""unsent":true""")
        assertThat(next).startsWith("entangler: static analysis could not be completed here for $SOURCE: could not parse it.")
        assertThat(next).isEqualTo(late)
        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
    }

    @Test
    fun `repeats a file's one-time warning in the next reply if the hook timed out`() {
        sync()
        hook("SessionStart")
        typed.on = true
        synced.main.resolve(SOURCE).writeText(LACKING)
        hook("PostToolUse", SHELL)
        looked()

        val late = said(hook("PostToolUse", SEARCH, guidance = late(Duration.ofSeconds(6))))
        val next = said(hook("PostToolUse", SEARCH))

        assertThat(late).contains("$SOURCE uses classes that no worktree of this repository has built")
        assertThat(next).isEqualTo(late)
        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
    }

    @Test
    fun `the Stop hook blocks again for the same reason if the first block timed out`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText("class A { unparsed }\n")
        hook("PostToolUse", SHELL)
        looked()

        val late = holding(hook("Stop", guidance = late(Duration.ofSeconds(61))))
        val entry = events.file.readLines().last()
        val next = holding(hook("Stop"))

        assertThat(late).startsWith("entangler: static analysis could not be completed here for $SOURCE: could not parse it.")
        assertThat(entry).contains(""""unsent":true""")
        assertThat(next).isEqualTo(late)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `repeats standing advice at the next prompt if the hook timed out`() {
        sync()

        val late = said(hook("SessionStart", guidance = late(Duration.ofSeconds(16))))
        val next = said(hook("UserPromptSubmit"))

        assertThat(late).startsWith("entangler: the analyzers behind the Gradle tasks detekt check each source file you change")
        assertThat(next).isEqualTo(late)
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
    }

    @Test
    fun `all remaining findings block Stop and the next reply includes those omitted`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(TWENTY)
        hook("PostToolUse", SHELL)
        looked()
        hook("UserPromptSubmit")

        val reason = held()
        val told = events.file.readLines().sumOf { parseObject(it)!!.list("told").size }
        val next = said(hook("UserPromptSubmit"))

        assertThat(lines(reason)).containsExactlyElementsIn(2..21).inOrder()
        assertThat(told).isEqualTo(15)
        assertThat(lines(next)).containsExactlyElementsIn(17..21).inOrder()
    }

    @Test
    fun `rechecks an unchanged file at turn end if analyzer rules changed`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        marked.strict = false

        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `skips recording an analysis already reported if nothing changed before turn end`() {
        sync()
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()
        hook("UserPromptSubmit")

        hook("Stop")

        assertThat(parseObject(events.file.readLines().last())!!.list("analyses")).isEmpty()
    }

    @Test
    fun `rechecks the checkout at turn end only if a tool could have changed a file unnoticed`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()
        assertThat(hook("PreToolUse", SHELL)).contains(OTHER)
        synced.main.resolve(LATER).writeText(MARKED)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", EDIT)
        settle()

        val afterAnEdit = held()
        hook("PostToolUse", SEARCH)
        hook("Stop")
        settle()
        val afterASearch = held()

        assertThat(afterAnEdit).contains(OTHER)
        assertThat(afterAnEdit).contains("3:1 detekt Marked")
        assertThat(afterAnEdit).doesNotContain(LATER)
        assertThat(afterASearch).contains(LATER)
    }

    @Test
    fun `defers findings until after a shell command if the agent cannot receive pre-call feedback`() {
        fun agy(event: String, more: String = ""): String {
            val read = AGY.event(HookPayload.read("""{"hookEventName":"$event","conversationId":"s","cwd":"${synced.main}"$more}""")!!)!!
            return AGY.reply(read, guidance.handle(read))
        }
        sync()
        agy("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        agy("PostToolUse", AGY_SHELL)
        looked()

        val before = agy("PreToolUse", AGY_SHELL)
        val after = agy("PostToolUse", """$AGY_SHELL,"result":"done"""")

        assertThat(before).isEqualTo("{}")
        assertThat(parseObject(after)!!.str("overwriteResult")).startsWith("done\n\n")
        assertThat(after).contains(OTHER)
    }

    @Test
    fun `always rechecks at turn end if the harness reports only shell commands and patches`() {
        sync()
        hook("SessionStart", harness = CODEX)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL, CODEX)
        looked()
        assertThat(hook("PreToolUse", SHELL, CODEX)).contains(OTHER)
        synced.main.resolve(LATER).writeText(MARKED)
        hook("Stop", harness = CODEX)
        settle()

        assertThat(held(harness = CODEX)).contains(LATER)
    }

    @Test
    fun `retries a failed git check at turn end`() {
        sync()
        hook("SessionStart")
        val merging = synced.main.resolve(".git/MERGE_HEAD").also { it.writeText("") }
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)

        assertThat(hook("Stop")).isEqualTo(NOTHING)
        Files.delete(merging)

        assertThat(held()).contains(OTHER)
    }

    @Test
    fun `blocks the end of the turn once for a file no analyzer could check`() {
        sync()
        synced.main.resolve(SOURCE).writeText(UNCOMPILED)
        hook("PostToolUse", EDIT)
        settle()

        val reason = holding(hook("Stop"))

        assertThat(reason).startsWith("entangler: static analysis could not be completed here for ")
        assertThat(reason).contains(SOURCE)
        assertThat(parseObject(events.file.readLines().last())!!.int("unanalyzed")).isEqualTo(1)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `warns once with the build task for classes no worktree built without blocking turn end`() {
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(LACKING)
        val edited = hook("PostToolUse", EDIT)
        settle()

        val told = edited + hook("UserPromptSubmit")

        assertThat(told).contains(SOURCE)
        assertThat(told).contains(
            " uses classes that no worktree of this repository has built: the debug test fixtures of lib. The analyzers that " +
                "resolve types cannot check it until those are built, and the unresolved references may not be errors in your " +
                "change. This Gradle task builds them: :lib:compileDebugTestFixturesKotlin. The file is checked again here once " +
                "they are built."
        )
        assertThat(hook("UserPromptSubmit")).isEqualTo(NOTHING)
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports unchecked lint rules once per module per session without blocking turn end`() {
        sync()
        synced.main.resolve(SOURCE).writeText(LISTING)
        val first = hook("PostToolUse", EDIT)
        settle()
        val told = first + hook("UserPromptSubmit")
        val logged = events.file.readLines().mapNotNull { parseObject(it)!!.list("unchecked").takeIf { rules -> rules.isNotEmpty() } }
        synced.main.resolve(OTHER).writeText(LISTING)
        val second = hook("PostToolUse", CALLER_EDIT)
        settle()
        val again = second + hook("UserPromptSubmit")
        synced.main.resolve(ELSEWHERE).parent.createDirectories()
        synced.main.resolve(ELSEWHERE).writeText(LISTING)
        val third = hook("PostToolUse", ELSEWHERE_EDIT)
        settle()
        val elsewhere = third + hook("UserPromptSubmit")

        assertThat(told).contains(
            "entangler: lint here cannot check ListsFiles, WalksFiles in app: could not check two. Findings from those rules do not " +
                "come from entangler while that is so. Only :app:lintDebug reports them."
        )
        assertThat(told.split("cannot check")).hasSize(2)
        assertThat(logged.map { rules -> rules.map { it.toString() } }).containsExactly(listOf("\"ListsFiles\"", "\"WalksFiles\""))
        assertThat(again).doesNotContain("cannot check")
        assertThat(elsewhere).contains("cannot check ListsFiles, WalksFiles in lib: could not check two.")
        assertThat(elsewhere).contains("Only :lib:lintDebug reports them.")
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports an unchecked variant once per module per session without blocking Stop`() {
        typed.on = true
        sync()
        synced.main.resolve(SOURCE).writeText(DEBUG_ONLY)
        val first = hook("PostToolUse", EDIT)
        settle()
        val told = first + hook("UserPromptSubmit")
        synced.main.resolve(OTHER).writeText(DEBUG_ONLY)
        val second = hook("PostToolUse", CALLER_EDIT)
        settle()
        val again = second + hook("UserPromptSubmit")

        assertThat(told).contains(
            "entangler: detekt-tr here cannot check compiler errors for release in app: not checked for release: the release classes of " +
                "app are not built here. Findings from those rules do not come from entangler while that is so. " +
                "Only :app:compileReleaseKotlin reports them."
        )
        assertThat(told.split("cannot check")).hasSize(2)
        assertThat(again).doesNotContain("cannot check")
        assertThat(hook("Stop")).isEqualTo(NOTHING)
    }

    @Test
    fun `reports unchecked rules at the next prompt if turn end reads the lint result first`() {
        sync()
        hook("SessionStart", harness = CODEX)
        synced.main.resolve(SOURCE).writeText(LISTING)
        hook("PostToolUse", SHELL, CODEX)
        looked()

        val stopped = hook("Stop", harness = CODEX)
        val prompted = hook("UserPromptSubmit", harness = CODEX)

        assertThat(stopped).isEqualTo(NOTHING)
        assertThat(prompted).contains("entangler: lint here cannot check ListsFiles, WalksFiles in app: could not check two.")
        assertThat(hook("UserPromptSubmit", harness = CODEX)).isEqualTo(NOTHING)
    }
}
