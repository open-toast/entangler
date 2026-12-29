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
import com.toasttab.entangler.cli.Report
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.Locale
import kotlin.io.path.writeText

private val LINES =
    listOf(
        """{"session":"a","harness":"claude","event":"PostToolUse","micros":1000,"withheld":2,""" +
            """"analyses":[{"analyzer":"lint","outcome":"OK","micros":40000,"cached":false},""" +
            """{"analyzer":"lint","outcome":"OK","cached":true}],""" +
            """"told":[{"analyzer":"lint","rule":"NewApi"}]}""",
        """{"session":"a","harness":"claude","event":"PostToolUse","micros":3000}""",
        """{"session":"b","harness":"codex","event":"PreToolUse","micros":9000,"tasks":{"asked":"detekt lint","verdict":"nothing found"}}""",
        """{"session":"a","harness":"claude","event":"Stop","micros":5000,"blocked":true,"resolved":2,"unresolved":1}""",
        "cut off mid-wr",
    )
private val LOG = LINES.joinToString("\n")

class ReportTest {
    private val log = Files.createTempDirectory("report").resolve("events.jsonl")

    @Test
    fun `reports when the log has never been written`() {
        assertThat(Report.render(log)).isEqualTo("no events recorded yet\n")
    }

    @Test
    fun `counts events by hook, analyzer, rule, Gradle verdict and turn end`() {
        log.writeText(LOG)

        val report = Report.render(log).lines().map { it.trim().replace(Regex(" +"), " ") }

        assertThat(report).containsAtLeast(
            "events 4, sessions 2",
            "claude PostToolUse n=2 p50=1.0 p90=1.0 max=3.0",
            "codex PreToolUse n=1 p50=9.0 p90=9.0 max=9.0",
            "lint n=2 cached=1 p50=40.0 p90=40.0 {OK=2}",
            "findings told to the agent: 1, withheld as unreliable: 2",
            "1 lint NewApi",
            "Gradle asked for tasks the analyzers repeat: 1 times, in 1 of 2 sessions",
            "1 nothing found: detekt lint",
            "turn ends 1, blocked 1, findings fixed before the turn ended 2, still present 1",
        )
    }

    @Test
    fun `uses a decimal point for times in every locale`() {
        log.writeText(LOG)
        val usual = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)

        val report =
            try {
                Report.render(log)
            } finally {
                Locale.setDefault(usual)
            }

        assertThat(report).contains("p50=1.0 ")
    }

    @Test
    fun `counts failures by analyzer and error and shows when and where each last occurred`() {
        val lines =
            listOf(
                """{"at":1798147082000,"analyses":[{"file":"app/A.kt","analyzer":"lint","outcome":"FAILED","note":"boom\nat X"}]}""",
                """{"at":1798150682000,"analyses":[{"file":"app/B.kt","analyzer":"lint","outcome":"FAILED","note":"boom\nat Y"},""" +
                    """{"file":"app/B.kt","analyzer":"detekt","outcome":"OK"}]}""",
            )
        log.writeText(lines.joinToString("\n"))

        val report = Report.render(log).lines().map { it.trim() }

        assertThat(report).containsAtLeast("analyses that failed: 2", "2 lint: boom, last 2026-12-24T22:18 in app/B.kt")
    }
}
