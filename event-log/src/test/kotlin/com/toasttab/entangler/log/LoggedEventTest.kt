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

package com.toasttab.entangler.log

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val STOP =
    """{"at":5,"session":"s","harness":"claude","event":"Stop","tool":null,"micros":7,"pending":0,"withheld":0,"later":0,"blocked":true,""" +
        """"unresolved":1,"resolved":0,"unanalyzed":0,"unread":1,"replanned":2,"unfinished":3,""" +
        """"steps":{"scans":1,"wiring":2,"planning":3,"sync":4,"gather":5,"files":6},"listed":["subagent:running:a"],""" +
        """"heard":true,"held":false,"hold":["findings","unread"],""" +
        """"analyses":[{"file":"A.kt","analyzer":"detekt",""" +
        """"outcome":"OK","micros":3,"cached":false,"findings":1,"note":null}],"told":[{"file":"A.kt","analyzer":"detekt","rule":"R","line":2}]}"""
private const val SHELL =
    """{"at":5,"session":"s","harness":"claude","event":"PreToolUse","agent":"a","tool":"Bash","worktrees":["/repo"],"micros":7,""" +
        """"pending":0,"withheld":0,""" +
        """"later":0,"blocked":false,"tasks":{"asked":"detekt","verdict":"nothing found","about":"detekt","files":1,"findings":0},""" +
        """"heard":true,"unsent":true,"notices":["tasks"],"analyses":[],"told":[]}"""

class LoggedEventTest {
    @Test
    fun `writing a parsed event reproduces the original line`() {
        assertThat(LoggedEvent.read(STOP)!!.line()).isEqualTo(STOP)
        assertThat(LoggedEvent.read(SHELL)!!.line()).isEqualTo(SHELL)
    }

    @Test
    fun `reads event details, analyses and reported findings from a log line`() {
        val stop = LoggedEvent.read(STOP)!!
        val shell = LoggedEvent.read(SHELL)!!

        assertThat(stop.copy(analyses = emptyList(), told = emptyList())).isEqualTo(
            LoggedEvent(
                at = 5,
                session = "s",
                harness = "claude",
                event = "Stop",
                micros = 7,
                blocked = true,
                unresolved = 1,
                resolved = 0,
                unanalyzed = 0,
                unread = 1,
                replanned = 2,
                unfinished = 3,
                steps = StopSteps(1, 2, 3, 4, 5, 6),
                listed = listOf("subagent:running:a"),
                heard = true,
                held = false,
                hold = listOf("findings", "unread"),
            )
        )
        assertThat(stop.analyses).containsExactly(LoggedAnalysis("A.kt", "detekt", "OK", 3, false, 1))
        assertThat(stop.told).containsExactly(ToldFinding("A.kt", "detekt", "R", 2))
        assertThat(shell.agent).isEqualTo("a")
        assertThat(shell.tool).isEqualTo("Bash")
        assertThat(shell.worktrees).containsExactly("/repo")
        assertThat(stop.worktrees).isNull()
        assertThat(shell.tasks).isEqualTo(TasksAsked("detekt", "nothing found", "detekt", 1, 0))
        assertThat(shell.notices).containsExactly("tasks")
        assertThat(listOf(shell.heard, shell.unsent, shell.held, shell.hold)).containsExactly(true, true, null, null).inOrder()
    }

    @Test
    fun `defaults missing event fields and ignores unknown ones`() {
        val bare = LoggedEvent.read("""{"session":"s","event":"Stop","since":"later"}""")!!

        assertThat(bare.session).isEqualTo("s")
        assertThat(bare.tool).isNull()
        assertThat(bare.unresolved).isNull()
        assertThat(bare.analyses).isEmpty()
    }

    @Test
    fun `omitted fields in a reported finding read back as empty`() {
        val read = LoggedEvent.read("""{"session":"s","event":"Stop","told":[{"file":"A.kt","line":3},{}]}""")!!

        assertThat(read.told).containsExactly(ToldFinding(file = "A.kt", line = 3), ToldFinding()).inOrder()
    }

    @Test
    fun `returns null for invalid events or fields of the wrong type`() {
        assertThat(LoggedEvent.read("not json")).isNull()
        assertThat(LoggedEvent.read("""[1]""")).isNull()
        assertThat(LoggedEvent.read("""{"session":"s","micros":"fast"}""")).isNull()
    }
}
