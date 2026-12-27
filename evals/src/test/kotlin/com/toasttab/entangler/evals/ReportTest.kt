package com.toasttab.entangler.evals

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

private val RESULTS =
    listOf(
        """{"run":"rename-claude-m-on-1","task":"rename","level":"easy","harness":"claude","model":"m","arm":"on","seconds":100.5,"cost_usd":0.125,"turns":3,"gradle_runs":1,"gradle_seconds":20.5,"check_passes":true,"accepted":true,"tests_added":2,"entangler":{"hook_seconds":0.25,"analyses":4,"analyses_cached":1,"findings_told":2,"stops_held":0}}""",
        """{"run":"rename-claude-m-on-2","task":"rename","level":"easy","harness":"claude","model":"m","arm":"on","seconds":102.5,"cost_usd":0.375,"turns":3,"gradle_runs":2,"gradle_seconds":22.5,"check_passes":false,"accepted":true,"tests_added":3,"entangler":{"hook_seconds":0.35,"analyses":7,"analyses_cached":2,"findings_told":3,"stops_held":1}}""",
        """{"run":"rename-claude-m-off-3","task":"rename","level":"easy","harness":"claude","model":"m","arm":"off","seconds":200.0,"cost_usd":1.005,"turns":3,"gradle_runs":5,"gradle_seconds":90.0,"check_passes":true,"accepted":false,"tests_added":1,"entangler":null}""",
        """{"run":"planner-codex-n-off-4","task":"planner","level":"heavy","harness":"codex","model":"n","arm":"off","seconds":900.0,"cost_usd":null,"turns":9,"gradle_runs":7,"gradle_seconds":300.0,"check_passes":true,"accepted":true,"tests_added":30,"entangler":null}""",
        """{"run":"planner-codex-n-off-5","task":"planner","level":"heavy","harness":"codex","model":"n","arm":"off","seconds":900.0,"cost_usd":3.0,"turns":0,"gradle_runs":7,"gradle_seconds":300.0,"check_passes":true,"accepted":true,"tests_added":30,"entangler":null}""",
        """{"run":"planner-codex-n-off-6","task":"planner","level":"heavy","harness":"codex","model":"n","arm":"off","seconds":900.0,"cost_usd":3.0,"turns":4,"ran":false,"gradle_runs":7,"gradle_seconds":300.0,"check_passes":true,"accepted":true,"tests_added":30,"entangler":null}""",
    )
private val REPORT =
    """
    | Level | Task | Model | Entangler | Runtime | Cost | Gradle runs | In Gradle | `check` passes | Hidden test passes | Tests added | Sessions |
    |---|---|---|---|---|---|---|---|---|---|---|---|
    | easy | rename | claude, m | off | 200 s | $1.00 | 5 | 90 s | 1 of 1 | 0 of 1 | 1 | 1 |
    | easy | rename | claude, m | on | 102 s | $0.25 | 2 | 22 s | 1 of 2 | 2 of 2 | 2 | 2 |
    | heavy | planner | codex, n | off | 900 s | no rate | 7 | 300 s | 1 of 1 | 1 of 1 | 30 | 1 |

    What entangler did in the sessions it ran in, and the same task and model without it:

    | Task | Model | Runtime with / without | Cost with / without | In Gradle with / without | In entangler's hooks | Analyses (from memory) | Findings told | Turns held |
    |---|---|---|---|---|---|---|---|---|
    | rename | claude, m | 102 / 200 s | $0.25 / $1.00 | 22 / 90 s | 0.3 s | 6 (2) | 2 | 0 |

    By level, summed over one median session per task and model:

    | Level | Entangler | Runtime | Cost | In Gradle | `check` passes | Hidden test passes |
    |---|---|---|---|---|---|---|
    | easy | off | 200 s | $1.00 | 90 s | 1 of 1 | 0 of 1 |
    | easy | on | 102 s | $0.25 | 22 s | 1 of 2 | 2 of 2 |
    | heavy | off | 900 s | $0.00 | 300 s | 1 of 1 | 1 of 1 |

    4 sessions, $1.50 in all where the cost is known.

    """.trimIndent()

class ReportTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        Files.createTempDirectory(given.toRealPath(), "evals")

    @Test
    fun `reports each task, model and arm, entangler's impact and results by level`() {
        assertThat(report(ran(RESULTS.map { json(it) }))).isEqualTo(REPORT)
    }

    @Test
    fun `prints only table headers when there are no sessions`() {
        assertThat(report(emptyList()).lines().filter { it.startsWith("| ") && !it.startsWith("| Level") && !it.startsWith("| Task") }).isEmpty()
        assertThat(report(emptyList())).endsWith("\n0 sessions, $0.00 in all where the cost is known.\n")
    }

    @Test
    fun `rejects sessions with unknown levels`() {
        val row = json(RESULTS.first().replace("easy", "tiny"))

        assertThrows<NoSuchElementException> { report(listOf(row)) }
    }

    @Test
    fun `reports results from the specified file`() {
        val home = temporary()
        val file = home.file("elsewhere.jsonl", RESULTS.joinToString("\n"))

        val result = evals(FakeMachine(home.toString()), places(home)).test(listOf("report", file.toString()))

        assertThat(result.stdout).isEqualTo(REPORT)
        assertThat(result.statusCode).isEqualTo(0)
    }

    @Test
    fun `uses checkout results when no file is specified`() {
        val home = temporary()
        home.file("checkout/evals/var/results.jsonl", RESULTS.take(1).joinToString("\n"))

        val result = evals(FakeMachine(home.toString()), places(home)).test(listOf("report"))

        assertThat(result.stdout).endsWith("1 sessions, $0.12 in all where the cost is known.\n")
    }

    @Test
    fun `rejects reports with no results`() {
        val home = temporary()

        val result = evals(FakeMachine(home.toString()), places(home)).test(listOf("report"))

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).isEqualTo("no results at ${home.resolve("checkout/evals/var/results.jsonl")}\n")
    }
}
