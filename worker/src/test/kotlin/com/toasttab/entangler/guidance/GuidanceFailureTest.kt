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
import com.toasttab.entangler.analyzer.api.int
import com.toasttab.entangler.gitOutput
import com.toasttab.entangler.harness.NOTHING
import com.toasttab.entangler.parseObject
import com.toasttab.entangler.workspace.readCommitted
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createParentDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readLines
import kotlin.io.path.writeText

@Timeout(120)
internal class GuidanceFailureTest(
    @TempDir temporary: Path
) : GuidanceSetup(temporary) {
    @Test
    fun `answers the event and reports findings once even if writing the event log fails`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()
        events.full = true

        val told = said(hook("PostToolUse", SEARCH))
        val ended = holding(hook("Stop"))
        events.full = false

        assertThat(told).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(ended).isEqualTo(naming(OTHER, asserted(2)))
        assertThat(hook("PostToolUse", SEARCH)).isEqualTo(NOTHING)
        assertThat(failures).hasSize(2)
        assertThat(failures.first()).isEqualTo("writing an event of session s to the event log: java.io.IOException: Too many open files")
    }

    @Test
    fun `logs a failed scan, reports the unread checkout once at turn end and finds command changes on retry`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)
        val failing = AtomicInteger(2)
        reading = {
            if (failing.getAndDecrement() > 0) {
                throw IOException("Too many open files")
            }
        }
        hook("PostToolUse", SHELL)
        guidance.settle("s")

        val first = holding(hook("Stop"))
        val second = holding(hook("Stop"))

        assertThat(first).isEqualTo(unanswered())
        assertThat(second).isEqualTo(naming(OTHER, asserted(2)))
        assertThat(failures).hasSize(2)
        assertThat(failures.first()).startsWith("taking in what a look at ${synced.main} found: ")
        assertThat(failures.first()).endsWith("java.io.IOException: Too many open files")
    }

    @Test
    fun `logs background planning failures and replans the file at turn end`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)
        marked.crash = NoClassDefFoundError("a class of the analyzer")
        hook("PostToolUse", SHELL)
        looked()
        marked.crash = null

        val ended = holding(hook("Stop"))

        assertThat(failures).isNotEmpty()
        assertThat(failures.toSet())
            .containsExactly("planning the analyses of $OTHER in ${synced.main}: java.lang.NoClassDefFoundError: a class of the analyzer")
        assertThat(ended).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `logs and drops a file if its post-build check fails and rechecks the others at the next interval`() {
        unsettle(AFTER)
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        git = { _, _ -> null }
        logic.changed(synced.main)
        git = once()

        ticks.pass()
        val waiting = ticks.waiting
        marked.rebuilding = false
        marked.plans.clear()
        ticks.pass()
        settle()

        assertThat(failures).hasSize(1)
        assertThat(failures.single()).startsWith("looking again at app/src/")
        assertThat(
            failures.single()
        ).endsWith(" in ${synced.main}, which a build unsettled: java.lang.IllegalStateException: git could not be started")
        assertThat(waiting).isEqualTo(1)
        assertThat(marked.plans.map { it.first }.distinct()).hasSize(1)
    }

    @Test
    fun `logs a wiring read failure during a checkout scan and keeps the changes the scan found`() {
        sync()
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(OTHER).writeText(MARKED)
        reading = { root ->
            git = { _, _ -> null }
            logic.changed(root)
            git = once()
        }
        hook("PostToolUse", SHELL)
        looked()

        val ended = holding(hook("Stop"))

        assertThat(failures)
            .containsExactly(
                "reading the wiring of ${synced.main} before a look at it is taken in: java.lang.IllegalStateException: git could not be started"
            )
        assertThat(ended).isEqualTo(naming(OTHER, asserted(2)))
    }

    @Test
    fun `answers the edit, logs the planning failure on the event thread and retries in the background`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        git = once()

        val edited = hook("PostToolUse", EDIT)
        settle()
        val ended = holding(hook("Stop"))

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(failures)
            .containsExactly("planning the analyses of $SOURCE in ${synced.main}: java.lang.IllegalStateException: git could not be started")
        assertThat(ended).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `retries the sync request on the next plan if background planning could not request it`() {
        synced.report(synced.main, ROOT_PROJECT, TYPED_PROJECT, emptyMap())
        sync()
        typed.on = true
        go.deleteExisting()
        synced.main.resolve("app/build.gradle").writeText("// app, with another dependency\n")
        hook("SessionStart")
        hook("PreToolUse", SHELL)
        synced.main.resolve(SOURCE).writeText(IGNORING)
        reading = { git = once() }
        hook("PostToolUse", SHELL)
        looked()
        val unasked = wirings.syncing(synced.worktree, SOURCE) == null
        synced.main.resolve(ELSEWHERE).createParentDirectories().writeText(CLEAN)

        hook("PostToolUse", ELSEWHERE_EDIT)
        settle()
        val asked = wirings.syncing(synced.worktree, SOURCE) != null
        letSync()

        assertThat(failures)
            .containsExactly("planning the analyses of $SOURCE in ${synced.main}: java.lang.IllegalStateException: git could not be started")
        assertThat(unasked).isTrue()
        assertThat(asked).isTrue()
    }

    @Test
    fun `logs a wiring read failure at event start and still replies with findings for the session file`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(MARKED)
        hook("PostToolUse", SHELL)
        looked()
        git = { _, _ -> null }
        logic.changed(synced.main)
        git = once()

        val told = said(hook("PostToolUse", SEARCH))

        assertThat(told).contains("$OTHER\n  2:1 detekt Marked")
        assertThat(failures)
            .containsExactly(
                "reading the wiring of ${synced.main} as an event begins: java.lang.IllegalStateException: git could not be started"
            )
    }

    @Test
    fun `logs a wiring read failure, replies to the edit and retries tracking the file in the background`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        git = { _, _ -> null }
        logic.changed(synced.main)
        git = once(2)

        val edited = hook("PostToolUse", EDIT)
        settle()
        val ended = holding(hook("Stop"))

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(failures)
            .containsExactly(
                "reading the wiring of ${synced.main} as an event begins: java.lang.IllegalStateException: git could not be started",
                "planning the analyses of $SOURCE in ${synced.main}: java.lang.IllegalStateException: git could not be started",
            )
            .inOrder()
        assertThat(ended).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `logs a failed baseline read, replies to the edit and compares against the baseline on background retry`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val failing = AtomicInteger(1)
        committed = { root, revision, paths ->
            if (failing.getAndDecrement() > 0) {
                throw IOException("Too many open files")
            }
            readCommitted(root, revision, paths)
        }

        val edited = hook("PostToolUse", EDIT)
        settle()
        val ended = holding(hook("Stop"))

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(failures).containsExactly("planning the analyses of $SOURCE in ${synced.main}: java.io.IOException: Too many open files")
        assertThat(ended).isEqualTo(naming(SOURCE, asserted(3)))
    }

    @Test
    fun `logs both failed baseline reads and reports the missing baseline once at turn end`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        committed = { _, _, _ -> throw IOException("Too many open files") }

        hook("PostToolUse", EDIT)
        settle()
        val ended = holding(hook("Stop"))

        assertThat(failures)
            .containsExactly(
                "planning the analyses of $SOURCE in ${synced.main}: java.io.IOException: Too many open files",
                "planning the analyses of $SOURCE in ${synced.main}: java.io.IOException: Too many open files",
            )
        assertThat(ended).isEqualTo(untraced(SOURCE))
    }

    @Test
    fun `wiring failures on both threads leave current contents pending for planning and a later reply`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(OTHER).writeText(CLEAN)
        hook("PostToolUse", CALLER_EDIT)
        settle()
        synced.main.resolve(OTHER).writeText(MARKED)
        unread(2)
        events.appending = {
            events.appending = {}
            unread(1)
        }

        val edited = hook("PostToolUse", CALLER_EDIT)
        val pending = parseObject(events.file.readLines().last())!!.int("pending")
        settle()
        val searched = hook("PostToolUse", SEARCH)

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(pending).isEqualTo(1)
        assertThat(searched).contains("2:1 detekt Marked")
        assertThat(failures)
            .containsExactly(
                "reading the wiring of ${synced.main} as an event begins: java.lang.IllegalStateException: git could not be started",
                "planning the analyses of $OTHER in ${synced.main}: java.lang.IllegalStateException: git could not be started",
                "planning the analyses of $OTHER in ${synced.main}: java.lang.IllegalStateException: git could not be started",
            )
            .inOrder()
    }

    @Test
    fun `wiring failures on both threads after the original read preserve the edit baseline`() {
        sync()
        hook("SessionStart")
        synced.main.resolve(SOURCE).writeText(AFTER)
        val arming = AtomicInteger(2)
        committed = { root, revision, paths ->
            if (arming.getAndDecrement() > 0) {
                unread(1)
            }
            readCommitted(root, revision, paths)
        }

        val edited = hook("PostToolUse", EDIT)
        settle()
        val ended = holding(hook("Stop"))

        assertThat(edited).isEqualTo(NOTHING)
        assertThat(failures)
            .containsExactly(
                "planning the analyses of $SOURCE in ${synced.main}: java.lang.IllegalStateException: git could not be started",
                "planning the analyses of $SOURCE in ${synced.main}: java.lang.IllegalStateException: git could not be started",
            )
        assertThat(ended).isEqualTo(naming(SOURCE, asserted(3)))
    }

    private fun unread(times: Int) {
        git = { _, _ -> null }
        logic.changed(synced.main)
        git = once(times)
    }

    private fun once(times: Int = 1): (Path, List<String>) -> String? {
        val failing = AtomicInteger(times)
        return { root, arguments ->
            check(failing.getAndDecrement() <= 0) { "git could not be started" }
            gitOutput(root, arguments)
        }
    }
}
