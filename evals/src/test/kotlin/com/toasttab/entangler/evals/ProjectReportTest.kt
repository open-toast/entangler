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

package com.toasttab.entangler.evals

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories

private val RESULTS =
    listOf(
        """{"run":"a-claude-claude-m-off-1000","stream":"one","task":"a","level":"easy","harness":"claude","model":"claude-m","arm":"off","seconds":600.0,"cost_usd":2.5,"tokens":{"input":1000,"cached_input":2000000,"cache_write":500,"output":4000},"turns":5,"gradle_runs":3,"gradle_seconds":120.0,"deferred":true,"tests_before":1,"entangler":null}""",
        """{"run":"a-claude-claude-m-on-2000","stream":"one","task":"a","level":"easy","harness":"claude","model":"claude-m","arm":"on","seconds":300.0,"cost_usd":1.5,"tokens":{"input":500,"cached_input":1000000,"cache_write":0,"output":2500},"turns":4,"gradle_runs":1,"gradle_seconds":30.0,"deferred":true,"tests_before":1,"entangler":{"hook_seconds":1.25,"analyses":10,"analyses_cached":4,"findings_told":3,"stops_held":1}}""",
        """{"run":"a-claude-claude-m-on-2001","stream":"one","task":"a","level":"easy","harness":"claude","model":"claude-m","arm":"on","seconds":300.0,"cost_usd":1.5,"tokens":{"input":500,"cached_input":1000000,"cache_write":0,"output":2500},"turns":0,"gradle_runs":1,"gradle_seconds":30.0,"entangler":null}""",
    )
private val GRADES =
    listOf(
        """{"shape_passes":true,"checks":{"unit_tests":{"passes":true},"lint":{"passes":false}},"passes":false,"run":"a-claude-claude-m-off-1000"}""",
        """{"shape_passes":true,"checks":{"unit_tests":{"passes":true},"lint":{"passes":true}},"passes":true,"run":"a-claude-claude-m-on-2000"}""",
    )
private val TRANSCRIPT =
    listOf(
        """{"at":1.0,"event":{"type":"assistant","message":{"content":[{"type":"tool_use","name":"Bash","id":"a","input":{"command":"./gradlew :m:detekt"}}]}}}""",
        """{"at":91.0,"event":{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"a"}]}}}""",
        """{"at":92.0,"event":{"type":"assistant","message":{"content":[{"type":"tool_use","name":"Bash","id":"b","input":{"command":"./gradlew :m:test"}}]}}}""",
        """{"at":99.0,"event":{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"b"}]}}}""",
    )
private val REPORT =
    """
    Per model and level, median session, with / without entangler:

    | Model | Level | Cost | Runtime | In Gradle | Gradle runs | Static-analysis Gradle runs | Time in them | Tokens | Uncached tokens | Passes every check | Added to a baseline |
    |---|---|---|---|---|---|---|---|---|---|---|---|
    | m | easy | $1.50 / $2.50 | 5.0 min / 10.0 min | 0.5 min / 2.0 min | 1 / 3 | 0 / 1 | 0.0 min / 1.5 min | 1.00 M / 2.01 M | 3 k / 6 k | 0 of 1 / 0 of 1 | 1 / 0 |

    Which graded check failed, sessions with / without entangler:

    | Entangler | Graded sessions | shape | lint | unit_tests |
    |---|---|---|---|---|
    | with | 1 | 0 | 0 | 0 |
    | without | 1 | 0 | 1 | 0 |

    What entangler did in its sessions, median per session:

    | Model | Level | In hooks | Analyses (from memory) | Findings told | Turns held |
    |---|---|---|---|---|---|
    | m | easy | 1.2 s | 10 (4) | 3 | 1 |

    Each step, all streams at once:

    | Step | Task | Entangler | Sessions | Wall time | Summed session time | Summed Gradle time | Cost | Mean load | Passes every check |
    |---|---|---|---|---|---|---|---|---|---|
    | 1 | a | without | 1 | 11.7 min | 10 min | 2 min | $2.50 | 6 | 0 of 1 |
    | 2 | a | with | 1 | 6.7 min | 5 min | 0 min | $1.50 | 6 | 0 of 1 |

    2 sessions, $4.00 in all.

    """.trimIndent()

private fun recorded(variable: Path) {
    variable.file("results.jsonl", RESULTS.joinToString("\n"))
    variable.file("grades.jsonl", GRADES.joinToString("\n"))
    variable.file("runs/a-claude-claude-m-off-1000/transcript.jsonl", TRANSCRIPT.joinToString("\n"))
    variable.file(
        "runs/a-claude-claude-m-on-2000/change.diff",
        "diff --git a/m/lint-baseline.xml b/m/lint-baseline.xml\n+++ b/m/lint-baseline.xml\n+    <issue/>\n"
    )
    variable.file("steps.log", "900 step 1 off start a 1\n1700 step 1 off sessions-ended a 1\n1900 step 2 on start a 1\n")
    variable.file("load.log", "950 4.00\n1200 8.00\n1650 30.00\n2100 6.50\n")
}

class ProjectReportTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        given.toRealPath().resolve("evals").createDirectories()

    @Test
    fun `reports models, levels, failed checks, entangler's contribution and step details`() {
        val variable = temporary()
        recorded(variable)

        assertThat(projectReport(ran(rows(variable.resolve("results.jsonl"))), rows(variable.resolve("grades.jsonl")), variable))
            .isEqualTo(REPORT)
    }

    @Test
    fun `marks sessions without grades, transcripts, changes or steps as ungraded`() {
        val report = projectReport(ran(RESULTS.map { row<ResultRow>(it)!! }), emptyList(), temporary())

        assertThat(report).contains("| m | easy | $1.50 / $2.50 | 5.0 min / 10.0 min | 0.5 min / 2.0 min | 1 / 3 | 0 / 0 | 0.0 min / 0.0 min |")
        assertThat(report).contains("| 0 of 0 / 0 of 0 | 0 / 0 |")
        assertThat(report).contains("| with | 0 | 0 |\n| without | 0 | 0 |")
        assertThat(report)
            .contains(
                "| Summed Gradle time | Cost | Mean load | Passes every check |\n|---|---|---|---|---|---|---|---|---|---|\n\n"
            )
    }

    @Test
    fun `ignores deletions and blank added lines when counting baseline additions`() {
        val variable = temporary()
        recorded(variable)
        variable.file(
            "runs/a-claude-claude-m-on-2000/change.diff",
            "diff --git a/lint-Baseline.xml b/lint-Baseline.xml\n+++ b/x\n-    <issue/>\n+   \n"
        )

        val report = projectReport(ran(rows(variable.resolve("results.jsonl"))), rows(variable.resolve("grades.jsonl")), variable)

        assertThat(report).contains("| 1 of 1 / 0 of 1 | 0 / 0 |")
    }

    @Test
    fun `leaves missing arms blank by model and level and skips mean load for steps without data`() {
        val variable = temporary()
        variable.file("steps.log", "900 step 1 off start a 1\n")

        val report = projectReport(RESULTS.take(1).map { row<ResultRow>(it)!! }, emptyList(), variable)

        assertThat(report).contains("| m | easy | n/a / $2.50 | n/a / 10.0 min |")
        assertThat(report).contains("| 1 | a | without | 1 | 11.7 min | 10 min | 2 min | $2.50 | n/a | 0 of 0 |")
    }

    @Test
    fun `omits steps with no sessions`() {
        val variable = temporary()
        variable.file("steps.log", "900 step 1 off start a 1\n1900 step 2 on start b 1\n")

        val report = projectReport(RESULTS.take(1).map { row<ResultRow>(it)!! }, emptyList(), variable)

        assertThat(report).contains("| 1 | a | without | 1 |")
        assertThat(report).doesNotContain("| 2 | b |")
    }

    @Test
    fun `reports project results or fails if there are none`() {
        val directory = temporary()
        val project = project(directory, "")
        val program = evals(FakeMachine(directory.toString()), places(directory))

        val none = program.test(listOf("project", "report", "--project", project.file.toString()))
        recorded(project.variable)
        val some = program.test(listOf("project", "report", "--project", project.file.toString()))

        assertThat(none.stderr).isEqualTo("no results at ${project.results}\n")
        assertThat(none.statusCode).isEqualTo(1)
        assertThat(some.stdout).isEqualTo(REPORT)
    }
}
