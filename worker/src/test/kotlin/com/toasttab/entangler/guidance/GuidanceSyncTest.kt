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
import com.toasttab.entangler.FAILING_GRADLE
import com.toasttab.entangler.SPANS
import com.toasttab.entangler.Settings
import com.toasttab.entangler.USER_HOME
import com.toasttab.entangler.Unwatched
import com.toasttab.entangler.builtIn
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.session.Guidance
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal class GuidanceSyncTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    @Timeout(60)
    fun `replans a waiting file when sync finishes without another session event`() {
        changeBuild()
        hook("PostToolUse", EDIT)
        settle()
        marked.plans.clear()
        val gate = CountDownLatch(1)
        marked.planning = gate

        letSync()
        marked.held.acquire()
        gate.countDown()
        guidance.settle()

        assertThat(marked.plans.map { it.first }).contains(synced.main.resolve(SOURCE))
    }

    @Test
    @Timeout(60)
    fun `the Stop hook immediately after sync reuses the build setup from planning at sync completion`() {
        changeBuild()
        hook("PostToolUse", EDIT)
        settle()
        val before = marked.setups.size
        val gate = CountDownLatch(1)
        marked.planning = gate
        letSync()
        marked.held.acquire()
        marked.planning = null
        gate.countDown()
        guidance.settle()
        val paid = marked.setups.toList()
        marked.plans.clear()

        hook("Stop")
        val planned = marked.plans.map { it.first }

        assertThat(paid).hasSize(before + 1)
        assertThat(planned).contains(synced.main.resolve(SOURCE))
        assertThat(marked.setups).isEqualTo(paid)
    }

    @Test
    fun `defers type resolution findings during a build script sync and tells the agent once`() {
        changeBuild()

        val edited = said(hook("PostToolUse", EDIT))
        settle()
        val later = hook("PostToolUse", SEARCH)
        letSync()
        val first = hook("PostToolUse", SEARCH)
        settle()
        val synced = first + hook("PostToolUse", SEARCH)

        assertThat(edited).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(edited).contains("it cannot be said whether $SOURCE compiles for every variant the build has. That took ")
        assertThat(edited).endsWith("This waits for it and then prints it: ${home.launcher} check $SOURCE\n")
        assertThat(edited).doesNotContain("Ignored")
        assertThat(later).isEqualTo(NOTHING)
        assertThat(synced).contains("$SOURCE\\n  3:1 detekt-tr Ignored")
        assertThat(synced).doesNotContain("a build file changed")
    }

    @Test
    fun `blocks the turn once while the build script sync is running`() {
        changeBuild()
        val hurried =
            Guidance(
                SPANS,
                Worktrees(SPANS, Unwatched, USER_HOME),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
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
        hook("PostToolUse", EDIT)
        settle()
        glance()

        val held = holding(hook("Stop", guidance = hurried))
        val again = hook("Stop", ENDING_AGAIN, guidance = hurried)

        assertThat(held).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(held).endsWith(
            "Before you finish, run this, which waits for it and then prints what the analyzers find: ${home.launcher} check $SOURCE\n"
        )
        assertThat(guidance.left("s")).isEmpty()
        assertThat(again).isEqualTo(NOTHING)
    }

    @Test
    fun `a later turn ending during the same sync skips the wait`() {
        changeBuild()
        val hurried =
            Guidance(
                SPANS,
                Worktrees(SPANS, Unwatched, USER_HOME),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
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
        hook("PostToolUse", EDIT)
        settle()
        glance()
        hook("Stop", guidance = hurried)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `a later turn that edits the same file again skips waiting for the same running sync`() {
        changeBuild()
        val hurried =
            Guidance(
                SPANS,
                Worktrees(SPANS, Unwatched, USER_HOME),
                wirings,
                scheduler,
                builtIn,
                sessions,
                events,
                Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "0", "ENTANGLER_STOP_WAIT_MS" to "0")),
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
        hook("PostToolUse", EDIT)
        settle()
        glance()
        hook("Stop", guidance = hurried)
        synced.main.resolve(SOURCE).writeText(IGNORING + "class Later\n")
        hook("PostToolUse", EDIT, guidance = hurried)

        val later = assertTimeoutPreemptively(Duration.ofSeconds(10)) { holding(hook("Stop")) }

        assertThat(later).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
    }

    @Test
    fun `blocks the turn on new findings if the sync finishes as the turn ends`() {
        changeBuild()
        hook("PostToolUse", EDIT)
        go.writeText("")

        val stopped = holding(hook("Stop"))

        assertThat(stopped).isEqualTo(naming(SOURCE, "3:1 detekt-tr Ignored: ignores what the call returns"))
        assertThat(guidance.left("s").map { "${it.relPath} ${it.finding.line} ${it.finding.rule}" }).containsExactly("$SOURCE 3 Ignored")
    }

    @Test
    fun `turn end requests and waits for sync after an external edit to the module's build script`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(IGNORING)
        hook("PostToolUse", EDIT)
        settle()
        glance()
        go.deleteExisting()
        synced.main.resolve("app/build.gradle").writeText("// app, with another dependency\n")

        val held = holding(hook("Stop", guidance = brief(mapOf("ENTANGLER_STOP_WAIT_MS" to "0"))))
        val asked = wirings.syncing(synced.worktree, SOURCE) != null
        letSync()

        assertThat(held).startsWith("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(held).doesNotContain("Ignored")
        assertThat(asked).isTrue()
    }

    @Test
    fun `turn end reports failed sync backoff once after a build change and suppresses stale type findings`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(IGNORING)
        hook("PostToolUse", EDIT)
        settle()
        glance()
        synced.main.resolve("app/build.gradle").writeText("// app, with another dependency\n")
        synced.main.resolve("gradlew").writeText(FAILING_GRADLE)
        wirings.need(synced.worktree, SOURCE)
        wirings.settle(synced.worktree, SOURCE, SYNC_LIMIT)
        val runs = synced.runs(synced.main)

        val ended = holding(hook("Stop"))
        val again = hook("Stop")

        assertThat(ended)
            .startsWith(
                "entangler: static analysis did not run here on $SOURCE: a build script changed since the build was synced, and the " +
                    "sync of it failed at "
            )
        assertThat(ended).contains(" and is tried again at ")
        assertThat(ended).contains(": what $SOURCE compiles against is known once a sync goes through. ")
        assertThat(ended).doesNotContain("Ignored")
        assertThat(guidance.left("s")).isEmpty()
        assertThat(synced.runs(synced.main)).isEqualTo(runs)
        assertThat(again).doesNotContain("static analysis did not run here")
        assertThat(again).doesNotContain("Ignored")
    }

    @Test
    fun `turn end reports an unread source set once after sync and suppresses its type findings`() {
        val extra = "app/src/extra/E.kt"
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT.replace(""""script":""", """"sets": ["main"], "script":"""), emptyMap())
        sync()
        typed.on = true
        synced.main.resolve(extra).createParentDirectories().writeText(IGNORING)
        hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"$extra","old_string":"a","new_string":"b"}""")
        wirings.settle(synced.worktree, extra, SYNC_LIMIT)
        settle()
        val runs = synced.runs(synced.main)

        val ended = holding(hook("Stop"))
        val again = hook("Stop")

        assertThat(ended)
            .startsWith(
                "entangler: static analysis did not run here on $extra: what app/src/extra compiles against is not known: " +
                    "app/src/extra was added since it was synced, which the sync asked for at "
            )
        assertThat(ended).contains(" left as it is, so none is asked for until what a sync reads for it changes. ")
        assertThat(ended).doesNotContain("Ignored")
        assertThat(guidance.left("s")).isEmpty()
        assertThat(synced.runs(synced.main)).isEqualTo(runs)
        assertThat(again).isEqualTo(NOTHING)
    }

    @Test
    fun `checks pre-sync edits against the original content once the checkout syncs`() {
        synced.main.resolve(SOURCE).writeText(AFTER)

        assertThat(hook("PostToolUse", EDIT)).isEqualTo(NOTHING)
        assertThat(go.exists()).isFalse()
        letSync()
        val stopped = hook("Stop")
        val left = guidance.left("s")

        assertThat(holding(stopped)).isEqualTo(naming(SOURCE, asserted(3)))
        assertThat(left.map { "${it.relPath} ${it.finding.line} ${it.finding.rule}" }).containsExactly("$SOURCE 3 Marked")
    }

    @Test
    fun `a shell edit before the first sync requests a sync and gets checked when it finishes`() {
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(SOURCE).writeText(AFTER)
        hook("PostToolUse", SHELL)
        guidance.settle("s")
        val asked = wirings.syncing(synced.worktree, SOURCE) != null

        letSync()
        val stopped = hook("Stop")

        assertThat(asked).isTrue()
        assertThat(holding(stopped)).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `a shell checkout that changes a module's build script triggers sync and defers stale type findings`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        synced.git("checkout", "--quiet", "-b", "other")
        synced.main.resolve("app/build.gradle").writeText("// app, with another dependency\n")
        synced.git("commit", "--quiet", "--all", "-m", "another dependency")
        synced.git("checkout", "--quiet", "-")
        sync()
        typed.on = true
        synced.main.resolve(SOURCE).writeText(IGNORING)
        hook("PostToolUse", EDIT)
        settle()
        glance()
        go.deleteExisting()
        hook("PreToolUse", SHELL)
        synced.git("checkout", "--quiet", "other")

        hook("PostToolUse", SHELL)
        looked()
        val asked = wirings.syncing(synced.worktree, SOURCE) != null
        val during = hook("PostToolUse", SEARCH)
        letSync()
        settle()
        val stopped = hook("Stop")

        assertThat(asked).isTrue()
        assertThat(during).contains("entangler: a build file changed, and Gradle is being asked how the build is set up now.")
        assertThat(during).doesNotContain("Ignored")
        assertThat(holding(stopped)).contains("3:1 detekt-tr Ignored")
    }

    @Test
    fun `explains once when a build script change queues a sync behind another checkout's sync`() {
        changeBuild()
        val other = linked()
        synced.report(other.root, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        other.root.resolve("gradlew").writeText(synced.main.resolve("gradlew").readText())
        other.root.resolve("settings.gradle").writeText("include ':app'\n// another build logic\n")
        wirings.need(other, SOURCE)
        while (!wirings.running(other)) {
            Thread.onSpinWait()
        }

        val edited = said(hook("PostToolUse", EDIT))
        settle()
        val later = hook("PostToolUse", SEARCH)
        letSync()

        assertThat(edited)
            .startsWith(
                "entangler: a build file changed, and the sync that asks Gradle how the build is set up now has not started: it " +
                    "begins after the sync of ${other.root} ., which has run for "
            )
        assertThat(
            edited
        ).contains(". Until it has run, it cannot be said whether $SOURCE compiles for every variant the build has. It was asked for ")
        assertThat(edited).endsWith("This waits for it and then prints it: ${home.launcher} check $SOURCE\n")
        assertThat(later).isEqualTo(NOTHING)
    }
}
