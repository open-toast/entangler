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
import com.toasttab.entangler.harness.NOTHING
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.writeText

@Timeout(120)
internal class GuidanceFailureTest : GuidanceSetup() {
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
}
