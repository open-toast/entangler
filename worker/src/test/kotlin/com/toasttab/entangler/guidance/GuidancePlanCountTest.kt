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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD
import java.util.concurrent.CountDownLatch
import kotlin.io.path.writeText

@Timeout(120)
internal class GuidancePlanCountTest : GuidanceSetup() {
    @Test
    fun `editing 5 files once each takes 30 analyzer plans by the last edit and 40 by turn end`() {
        assertThat(edits(5)).isEqualTo(30 to 40)
    }

    @Test
    fun `editing 10 files once each takes 110 analyzer plans by the last edit and 130 by turn end`() {
        assertThat(edits(10)).isEqualTo(110 to 130)
    }

    @Test
    fun `editing 20 files once each takes 420 analyzer plans by the last edit and 460 by turn end`() {
        assertThat(edits(20)).isEqualTo(420 to 460)
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `turn end plans a file even when another session has all its planning slots blocked`() {
        sync()
        hook("SessionStart")
        hook("SessionStart", session = "other")
        hook("PreToolUse", SHELL)
        (1..4).forEach { synced.main.resolve("app/src/F$it.kt").writeText(MARKED) }
        val gate = CountDownLatch(1)
        marked.planning = gate
        try {
            hook("PostToolUse", SHELL)
            marked.held.acquire(4)
            marked.planning = null
            synced.main.resolve(OTHER).writeText(MARKED)
            hook("PostToolUse", CALLER_EDIT, session = "other")

            val ended = holding(hook("Stop", session = "other"))

            assertThat(ended).isEqualTo(naming(OTHER, asserted(2)))
        } finally {
            gate.countDown()
        }
    }

    @Test
    @Timeout(60, threadMode = SEPARATE_THREAD)
    fun `turn end names the unfinished file when another session blocks all slots on a single-session worker`() {
        val narrow = brief(mapOf("ENTANGLER_AGENT_SESSIONS" to "1"))
        sync()
        hook("SessionStart", guidance = narrow)
        hook("SessionStart", session = "other", guidance = narrow)
        hook("PreToolUse", SHELL, guidance = narrow)
        (1..4).forEach { synced.main.resolve("app/src/F$it.kt").writeText(MARKED) }
        val gate = CountDownLatch(1)
        marked.planning = gate
        try {
            hook("PostToolUse", SHELL, guidance = narrow)
            marked.held.acquire(4)
            marked.planning = null
            hook("PreToolUse", SHELL, session = "other", guidance = narrow)
            synced.main.resolve(OTHER).writeText(MARKED)
            hook("PostToolUse", SHELL, session = "other", guidance = narrow)
            narrow.looked("other")

            val ended = holding(hook("Stop", session = "other", guidance = narrow))

            assertThat(ended).startsWith("entangler: static analysis of $OTHER is not finished")
        } finally {
            gate.countDown()
        }
    }

    private fun edits(count: Int): Pair<Int, Int> {
        val files = (1..count).map { "app/src/F$it.kt" }
        files.forEach { synced.main.resolve(it).writeText(CLEAN) }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "files")
        sync()
        hook("SessionStart")
        settle()
        marked.plans.clear()
        for (file in files) {
            synced.main.resolve(file).writeText(MARKED)
            hook("PostToolUse", ""","tool_name":"Edit","tool_input":{"file_path":"$file","old_string":"a","new_string":"b"}""")
            settle()
        }
        val edited = marked.plans.size
        hook("Stop")
        settle()
        return edited to marked.plans.size
    }
}
