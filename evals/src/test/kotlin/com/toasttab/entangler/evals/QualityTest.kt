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
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.number
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

private const val SCORES =
    """{"correctness": 4, "completeness": 5, "idiom": 3, "scope": 5, "tests": 2, "overall": 4, "suppressions": 1, "defect": "d", "reason": "r"}"""
private const val NOTE =
    "\n\nThe working directory is a checkout of the codebase with this change applied. Before scoring, read what you need with your tools: " +
        "the changed files in full, the code they call, their callers, and neighboring code for the conventions in use. " +
        "Do not run anything and do not change any file."
private val JUDGE =
    listOf("claude", "-p", "--model", "judge-1", "--tools", "Read,Grep,Glob", "--allowedTools", "Read,Grep,Glob", "--strict-mcp-config") +
        listOf("--system-prompt", RUBRIC + NOTE, "--output-format", "json")
private const val GRADED =
    """"pass": 1, "judge": "judge-1", "access": "checkout", "diff_bytes": 8, "truncated": false, "cost_usd": 0.5, "correctness": 4,
       "completeness": 5, "idiom": 3, "scope": 5, "tests": 2, "overall": 4, "suppressions": 1, "defect": "d", "reason": "r""""
private const val TOLD = "zeta"
private val SECRETS = listOf(TOLD, "-on-", "-off-", "CHECK-NOTE", "lint", "passes", "accepted")
private val SESSIONS =
    listOf(
        """{"run":"r1","harness":"claude","model":"m","arm":"on"}""",
        """{"run":"r2","harness":"claude","model":"m","arm":"off"}""",
        """{"run":"r3","harness":"codex","model":"n","arm":"on"}""",
        """{"run":"r4","harness":"claude","model":"m","arm":"on"}""",
    )
private val GRADES =
    listOf(
        """{"run":"r1","pass":1,"correctness":5,"completeness":5,"idiom":5,"scope":5,"tests":5,"overall":5,"suppressions":0}""",
        """{"run":"r4","pass":1,"correctness":3,"completeness":3,"idiom":3,"scope":3,"tests":3,"overall":3,"suppressions":2}""",
        """{"run":"r2","pass":1,"correctness":1,"completeness":2,"idiom":3,"scope":4,"tests":5,"overall":2,"suppressions":1}""",
        """{"run":"r3","pass":1,"correctness":4,"completeness":4,"idiom":4,"scope":4,"tests":5,"overall":4,"suppressions":0}""",
        """{"run":"gone","pass":1,"correctness":1,"completeness":1,"idiom":1,"scope":1,"tests":1,"overall":1,"suppressions":9}""",
    )
private val AGAIN =
    listOf(
        """{"run":"r1","pass":2,"correctness":4,"completeness":4,"idiom":4,"scope":4,"tests":4,"overall":4,"suppressions":0}""",
        """{"run":"r2","pass":2,"correctness":2,"completeness":2,"idiom":3,"scope":4,"tests":5,"overall":2,"suppressions":1}""",
    )
private val TABLE =
    """

    Quality of each change, out of 100, and its parts from 1 to 5, as a model judged them from the task, the diff and the code:

    | Model | Entangler | Quality | Correctness | Completeness | Idiom | Scope | Tests | Overall | Sessions graded | Suppressions added |
    |---|---|---|---|---|---|---|---|---|---|---|
    | m | with | 75.0 | 4.00 | 4.00 | 4.00 | 4.00 | 4.00 | 4.00 | 2 | 2 |
    | m | without | 50.0 | 1.00 | 2.00 | 3.00 | 4.00 | 5.00 | 2.00 | 1 | 1 |
    | n | with | 80.0 | 4.00 | 4.00 | 4.00 | 4.00 | 5.00 | 4.00 | 1 | 0 |

    """.trimIndent()
private const val DISAGREEMENT =
    "\nJudge disagreement: a session's quality score differs by 15.0 between two passes, on average over 2 graded twice.\n"

private fun reply(result: String): Ran =
    Ran(0, """{"result": ${Json.encodeToString(String.serializer(), result)}, "total_cost_usd": 0.5}""", "")

private fun session(run: String, task: String): String =
    """{"run":"$run","task":"$task","harness":"claude","model":"$TOLD-model","arm":"on","turns":3,"passes":false,"accepted":false,""" +
        """"checks":{"lint":{"passes":false,"note":"CHECK-NOTE"}}}"""

private fun recorded(directory: Path, vararg runs: String): ProjectFile {
    val project = project(directory, "")
    places(directory)
    project.variable.file("results.jsonl", runs.joinToString("\n") { session(it, "a") })
    runs.forEach { project.runs.file("$it/change.diff", "diff $it\n") }
    return project
}

private fun noting(machine: FakeMachine): List<String> {
    val notes = Collections.synchronizedList(mutableListOf<String>())
    machine.answer = {
        notes.add("${Path.of(it[2]).name} ${if ("-R" in it) "revert" else "apply"} ${Path.of(it.last()).parent.name}")
        Ran(0, "", "")
    }
    machine.reply = {
        notes.add("${it.directory.name} judge ${it.input.substringAfter("DIFF\ndiff ").trim()}")
        reply(SCORES)
    }
    return notes
}

class QualityTest {
    @TempDir
    lateinit var given: Path

    private fun temporary(): Path =
        given.toRealPath().resolve("evals").createDirectories()

    private fun judged(machine: FakeMachine, project: ProjectFile, vararg more: String) =
        evals(machine, places(Path.of(machine.home)))
            .test(listOf("project", "quality", "--project", project.file.toString(), "--judge", "judge-1") + more)

    @Test
    fun `applies a project change, judges it in the checkout using the task and diff, then reverts it`() {
        val directory = temporary()
        val run = "a-claude-${TOLD}_model-on-1"
        val project = recorded(directory, run)
        val diff = project.runs.resolve("$run/change.diff").toString()
        val checkout = directory.resolve("one")
        val machine = FakeMachine(directory.toString())
        val homes = mutableListOf<String>()
        machine.reply = {
            val home = Path.of(it.environment.getValue("CLAUDE_CONFIG_DIR"))
            homes.add(home.listDirectoryEntries().single().name + " " + home.resolve("settings.json").readText())
            reply(SCORES)
        }

        val result = judged(machine, project, "--checkout", checkout.toString())

        val fed = machine.fed.single()
        assertThat(result.stderr).isEmpty()
        assertThat(result.stdout).isEqualTo("${run.padEnd(70)} overall 4  \$0.50\n")
        assertThat(fed.command).containsExactlyElementsIn(JUDGE).inOrder()
        assertThat(RUBRIC).startsWith("You are reviewing one change to a codebase.")
        assertThat(RUBRIC).endsWith("\"reason\": \"<one sentence on the overall score>\"}")
        assertThat(fed.directory).isEqualTo(checkout)
        assertThat(fed.input).isEqualTo("TASK\nDo A.\n\nDIFF\ndiff $run\n")
        assertThat(fed.limit).isEqualTo(Duration.ofMinutes(30))
        assertThat(fed.environment["HOME"]).isEqualTo(directory.toString())
        assertThat(homes).containsExactly("settings.json {\"env\":{\"A\":\"1\"},\"apiKeyHelper\":\"helper\"}")
        assertThat(Path.of(fed.environment.getValue("CLAUDE_CONFIG_DIR")).exists()).isFalse()
        assertThat(machine.ran)
            .containsExactly(
                listOf("git", "-C", checkout.toString(), "apply", "--whitespace=nowarn", diff),
                listOf("git", "-C", checkout.toString(), "apply", "-R", "--whitespace=nowarn", diff),
            )
            .inOrder()
        val graded = GRADED.replace("\"diff_bytes\": 8", "\"diff_bytes\": ${"diff $run\n".length}")
        assertThat(records(project.quality).single()).isEqualTo(json("{\"run\": \"$run\", $graded}"))
    }

    @Test
    fun `hides the arm, authoring model and check results from the judge`() {
        val directory = temporary()
        val project = recorded(directory, "a-claude-${TOLD}_model-on-1")
        project.runs.file("a-claude-${TOLD}_model-on-1/change.diff", "+val x = 1\n")
        val machine = FakeMachine(directory.toString())

        judged(machine, project, "--checkout", directory.resolve("one").toString())

        val fed = machine.fed.single()
        val told = fed.command + fed.input + fed.directory.toString() + fed.environment.values
        SECRETS.forEach { secret -> assertThat(told.filter { secret in it }).isEmpty() }
    }

    @Test
    fun `skips sessions already graded in this pass and respects the limit`() {
        val directory = temporary()
        val project = recorded(directory, "r1", "r2", "r3")
        val checkout = directory.resolve("one").toString()
        project.variable.file("quality.jsonl", "{\"run\":\"r1\",\"pass\":1}\n{\"run\":\"r3\",\"pass\":2}\n")
        val machine = FakeMachine(directory.toString())
        val notes = noting(machine)

        judged(machine, project, "--checkout", checkout, "--limit", "1")
        judged(machine, project, "--checkout", checkout)
        judged(machine, project, "--checkout", checkout)
        judged(machine, project, "--checkout", checkout, "--pass", "2")

        assertThat(notes.filter { " judge " in it }).containsExactly("one judge r2", "one judge r3", "one judge r1", "one judge r2").inOrder()
        assertThat(records(project.quality).drop(2).map { it.need("run") to it.number("pass") })
            .containsExactly("r2" to 1.0, "r3" to 1.0, "r1" to 2.0, "r2" to 2.0)
            .inOrder()
    }

    @Test
    fun `reverts changes after judge failures, skips patches that fail to apply and keeps judging`() {
        val directory = temporary()
        val project = recorded(directory, "r1", "r2", "r3")
        val machine = FakeMachine(directory.toString())
        val notes = noting(machine)
        val noted = machine.answer
        val scored = machine.reply
        machine.answer = { if (noted(it).status == 0 && "r2" in it.last() && "-R" !in it) Ran(1, "", "error: patch failed") else Ran(0, "", "") }
        machine.reply = { if (scored(it).status == 0 && "diff r1" in it.input) Ran(1, "", "boom") else reply(SCORES) }

        val result = judged(machine, project, "--checkout", directory.resolve("one").toString())

        assertThat(notes)
            .containsExactly(
                "one apply r1",
                "one judge r1",
                "one revert r1",
                "one apply r2",
                "one apply r3",
                "one judge r3",
                "one revert r3",
            )
            .inOrder()
        val printed = result.stdout.lines()
        assertThat(printed.first()).isEqualTo("FAILED r1: the judge ended with 1: boom")
        assertThat(printed[1]).startsWith("FAILED r2: git -C ${directory.resolve("one")} apply --whitespace=nowarn ")
        assertThat(printed.last { it.isNotEmpty() }).isEqualTo("${"r3".padEnd(70)} overall 4  \$0.50")
        assertThat(records(project.quality).map { it.need("run") }).containsExactly("r3")
        assertThat(result.statusCode).isEqualTo(0)
    }

    @Test
    fun `assigns changes round-robin with one judge at a time per checkout`() {
        val directory = temporary()
        val project = recorded(directory, "r1", "r2", "r3", "r4")
        val machine = FakeMachine(directory.toString())
        val notes = noting(machine)

        judged(machine, project, "--checkout", directory.resolve("one").toString(), "--checkout", directory.resolve("two").toString())

        assertThat(notes.filter { it.startsWith("one ") })
            .containsExactly(
                "one apply r1",
                "one judge r1",
                "one revert r1",
                "one apply r3",
                "one judge r3",
                "one revert r3",
            )
            .inOrder()
        assertThat(notes.filter { it.startsWith("two ") })
            .containsExactly(
                "two apply r2",
                "two judge r2",
                "two revert r2",
                "two apply r4",
                "two judge r4",
                "two revert r4",
            )
            .inOrder()
        assertThat(records(project.quality).map { it.need("run") }).containsExactly("r1", "r2", "r3", "r4")
    }

    @Test
    fun `stops judging if a change cannot be reverted`() {
        val directory = temporary()
        val project = recorded(directory, "r1", "r2")
        val machine = FakeMachine(directory.toString())
        machine.answer = { Ran(if ("-R" in it) 1 else 0, "", "") }
        machine.reply = { reply(SCORES) }

        val result = judged(machine, project, "--checkout", directory.resolve("one").toString())

        assertThat(result.statusCode).isEqualTo(1)
        assertThat(result.stderr).isEqualTo("stopped: could not take the change of r1 out of ${directory.resolve("one")} again\n")
        assertThat(machine.fed).hasSize(1)
    }

    @Test
    fun `reports where results were expected when a project has none to grade`() {
        val directory = temporary()
        val project = project(directory, "")
        val machine = FakeMachine(directory.toString())

        val refused = judged(machine, project, "--checkout", directory.toString())

        assertThat(refused.statusCode).isEqualTo(1)
        assertThat(refused.stderr).isEqualTo("no results at ${project.results}\n")
        assertThat(machine.fed).isEmpty()
    }

    @Test
    fun `requires an existing checkout to judge project changes`() {
        val directory = temporary()
        val project = recorded(directory, "r1")
        val machine = FakeMachine(directory.toString())

        val missing = judged(machine, project, "--checkout", directory.resolve("nowhere").toString())
        val none = judged(machine, project)

        assertThat(missing.statusCode).isEqualTo(1)
        assertThat(missing.stderr).isEqualTo("no checkout at ${directory.resolve("nowhere")}\n")
        assertThat(none.statusCode).isNotEqualTo(0)
        assertThat(none.stderr).contains("--checkout")
        assertThat(machine.fed).isEmpty()
        assertThat(machine.ran).isEmpty()
    }

    @Test
    fun `reports unreadable replies and out-of-range scores and continues with the next change`() {
        val directory = temporary()
        val project = recorded(directory, "r1", "r2", "r3")
        val machine = FakeMachine(directory.toString())
        machine.reply = {
            when {
                "diff r1" in it.input -> reply("I cannot score this.")
                "diff r2" in it.input -> reply(SCORES.replace("\"idiom\": 3", "\"idiom\": 6"))
                else -> reply("Here it is:\n```json\n$SCORES\n```\n")
            }
        }

        val result = judged(machine, project, "--checkout", directory.resolve("one").toString())

        assertThat(result.stdout.lines().take(2))
            .containsExactly(
                "FAILED r1: no JSON object in the reply: I cannot score this.",
                "FAILED r2: score out of range: ${json(SCORES.replace("\"idiom\": 3", "\"idiom\": 6"))}",
            )
            .inOrder()
        assertThat(records(project.quality).map { it.need("run") }).containsExactly("r3")
        assertThat(machine.ran.count { "-R" in it }).isEqualTo(3)
    }

    @Test
    fun `requires integer scores from 1 to 5 for each dimension and overall`() {
        val wrong = listOf("\"tests\": 0", "\"tests\": 2.5", "\"tests\": \"2\"", "\"tests\": true", "\"other\": 2")

        wrong.forEach { assertThrows<IllegalStateException> { scores(SCORES.replace("\"tests\": 2", it)) } }
        assertThrows<IllegalStateException> { scores(SCORES.replace("\"overall\": 4", "\"overall\": 6")) }
        assertThrows<IllegalStateException> { scores("{\"correctness\": 4") }
        assertThat(scores(SCORES)).isEqualTo(json(SCORES))
    }

    @Test
    fun `truncates long diffs for the judge and judges empty diffs without applying them`() {
        val directory = temporary()
        val project = recorded(directory, "r1", "r2")
        project.runs.file("r1/change.diff", "x".repeat(DIFF_LIMIT) + "y")
        project.runs.file("r2/change.diff", "")
        val machine = FakeMachine(directory.toString())
        machine.reply = { reply(SCORES) }

        judged(machine, project, "--checkout", directory.resolve("one").toString())

        val rows = records(project.quality)
        assertThat(machine.fed[0].input).isEqualTo("TASK\nDo A.\n\nDIFF\n" + "x".repeat(400_000))
        assertThat(machine.fed[1].input).isEqualTo("TASK\nDo A.\n\nDIFF\n")
        assertThat(rows.map { it.number("diff_bytes") }).containsExactly(400_001.0, 0.0).inOrder()
        assertThat(rows.map { it["truncated"].toString() }).containsExactly("true", "false").inOrder()
        assertThat(machine.ran.map { it.drop(3).take(2) })
            .containsExactly(listOf("apply", "--whitespace=nowarn"), listOf("apply", "-R"))
            .inOrder()
    }

    @Test
    fun `groups first-pass quality scores by model with one row per arm for each model`() {
        val report = qualityReport(SESSIONS.map { row<ResultRow>(it)!! }, GRADES.map { row<QualityGrade>(it)!! })

        assertThat(report).isEqualTo(TABLE)
    }

    @Test
    fun `reports disagreement between passes for sessions graded twice`() {
        val report = qualityReport(SESSIONS.map { row<ResultRow>(it)!! }, (GRADES + AGAIN).map { row<QualityGrade>(it)!! })

        assertThat(report).isEqualTo(TABLE + DISAGREEMENT)
    }

    @Test
    fun `omits the quality table if there are no first-pass grades`() {
        assertThat(qualityReport(SESSIONS.map { row<ResultRow>(it)!! }, AGAIN.map { row<QualityGrade>(it)!! })).isEmpty()
        assertThat(qualityReport(SESSIONS.map { row<ResultRow>(it)!! }, emptyList())).isEmpty()
    }

    @Test
    fun `the report ends with the quality table when results include grades`() {
        val home = temporary()
        val row =
            """{"run":"r1","task":"rename","level":"easy","harness":"claude","model":"claude-m","arm":"on","seconds":100.5,"cost_usd":0.125,""" +
                """"tokens":{},"turns":3,"gradle_runs":1,"gradle_seconds":20.5}"""
        val project = project(home, "")
        project.variable.file("results.jsonl", row.replace("r1", "r-1"))
        project.variable.file("quality.jsonl", GRADES.first().replace("r1", "r-1"))

        val report = evals(FakeMachine(home.toString()), places(home)).test(listOf("project", "report", "--project", project.file.toString()))

        assertThat(report.stdout).contains("1 sessions, \$0.12 in all.\n\nQuality of each change")
        assertThat(report.stdout).endsWith("| m | with | 100.0 | 5.00 | 5.00 | 5.00 | 5.00 | 5.00 | 5.00 | 1 | 0 |\n")
    }
}
