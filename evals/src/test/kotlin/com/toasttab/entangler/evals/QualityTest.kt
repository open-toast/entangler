package com.toasttab.entangler.evals

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.client.Ran
import com.toasttab.entangler.client.need
import com.toasttab.entangler.client.number
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import com.toasttab.entangler.client.run as execute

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
    | claude, m | with | 75.0 | 4.00 | 4.00 | 4.00 | 4.00 | 4.00 | 4.00 | 2 | 2 |
    | claude, m | without | 50.0 | 1.00 | 2.00 | 3.00 | 4.00 | 5.00 | 2.00 | 1 | 1 |
    | codex, n | with | 80.0 | 4.00 | 4.00 | 4.00 | 4.00 | 5.00 | 4.00 | 1 | 0 |

    """.trimIndent()
private const val DISAGREEMENT =
    "\nJudge disagreement: a session's quality score differs by 15.0 between two passes, on average over 2 graded twice.\n"

private fun reply(result: String): Ran {
    val printed =
        buildJsonObject {
            put("result", result)
            put("total_cost_usd", 0.5)
        }
    return Ran(0, printed.toString(), "")
}

private fun session(run: String, task: String): String =
    """{"run":"$run","task":"$task","harness":"claude","model":"$TOLD-model","arm":"on","turns":3,"passes":false,"accepted":false,""" +
        """"checks":{"lint":{"passes":false,"note":"CHECK-NOTE"}}}"""

private fun label(row: JsonObject): String =
    "${row.need("harness")}, ${row.need("model")}"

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
        Files.createTempDirectory(given.toRealPath(), "evals")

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
        assertThat(machine.ran).containsExactly(
            listOf("git", "-C", checkout.toString(), "apply", "--whitespace=nowarn", diff),
            listOf("git", "-C", checkout.toString(), "apply", "-R", "--whitespace=nowarn", diff),
        ).inOrder()
        val graded = GRADED.replace("\"diff_bytes\": 8", "\"diff_bytes\": ${"diff $run\n".length}")
        assertThat(records(project.quality).single()).isEqualTo(json("{\"run\": \"$run\", $graded}"))
    }

    @Test
    fun `hides the arm, authoring model and check results from the judge`() {
        val directory = temporary()
        val project = recorded(directory, "a-claude-${TOLD}_model-on-1")
        project.runs.file("a-claude-${TOLD}_model-on-1/change.diff", "+val x = 1\n")
        val home = temporary()
        val places = places(home)
        home.file("checkout/evals/var/results.jsonl", session("rename-claude-${TOLD}_model-on-1", "rename"))
        home.file("checkout/evals/var/runs/rename-claude-${TOLD}_model-on-1/repo/.git/HEAD", "")
        val machines = listOf(FakeMachine(directory.toString()), FakeMachine(home.toString()))
        machines.forEach { machine -> machine.answer = { Ran(0, if ("diff" in it) "+val x = 1\n" else "abc\n", "") } }

        judged(machines[0], project, "--checkout", directory.resolve("one").toString())
        evals(machines[1], places).test(listOf("quality", "--judge", "judge-1"))

        val told = machines.map { it.fed.single() }.flatMap { it.command + it.input + it.directory.toString() + it.environment.values }
        SECRETS.forEach { secret -> assertThat(told.filter { secret in it }).isEmpty() }
    }

    @Test
    fun `judges a to-do change in a copy of the session workspace with a neutral name`() {
        val home = temporary()
        val places = places(home)
        val run = "rename-claude-m-on-1"
        val repo = places.runs.resolve("$run/repo")
        home.file("checkout/evals/var/results.jsonl", session(run, "rename") + "\n" + session("rename-claude-m-off-2", "rename"))
        repo.file(".git/HEAD", "")
        val machine = FakeMachine(home.toString())
        machine.answer = { Ran(0, if ("diff" in it) "+val x\n" else "abc\n", "") }
        machine.reply = { reply(SCORES) }

        val result = evals(machine, places).test(listOf("quality", "--judge", "judge-1", "--command", "/opt/claude", "--threads", "1"))

        val fed = machine.fed.single()
        assertThat(result.stderr).isEmpty()
        assertThat(fed.command).containsExactlyElementsIn(listOf("/opt/claude") + JUDGE.drop(1)).inOrder()
        assertThat(fed.input).isEqualTo("TASK\nRename it.\n\nDIFF\n+val x\n")
        assertThat(fed.directory.name).isEqualTo("todo")
        assertThat(fed.directory.toString()).doesNotContain(run)
        assertThat(fed.directory.parent.parent.exists()).isFalse()
        assertThat(machine.ran.first()).containsExactly("cp", "-R", repo.toString(), fed.directory.toString()).inOrder()
        assertThat(machine.ran.drop(1).map { it.take(3) + it.drop(7) }).containsExactly(
            listOf("git", "-C", repo.toString(), "rev-list", "--max-parents=0", "HEAD"),
            listOf("git", "-C", repo.toString(), "add", "--all"),
            listOf("git", "-C", repo.toString(), "diff", "--cached", "abc"),
        ).inOrder()
        val graded = GRADED.replace("\"diff_bytes\": 8", "\"diff_bytes\": 7")
        assertThat(records(places.quality).single()).isEqualTo(json("{\"run\": \"$run\", $graded}"))
    }

    @Test
    fun `judges to-do changes with one judge per thread and a separate directory for each judge`() {
        val home = temporary()
        val places = places(home)
        val runs = listOf("r1", "r2", "r3")
        home.file("checkout/evals/var/results.jsonl", runs.joinToString("\n") { session(it, "rename") })
        runs.forEach { places.runs.file("$it/repo/.git/HEAD", "") }
        val machine = FakeMachine(home.toString())
        machine.answer = { Ran(0, if ("diff" in it) Path.of(it[2]).parent.name else "abc\n", "") }
        machine.reply = { reply(SCORES) }

        evals(machine, places).test(listOf("quality", "--judge", "judge-1", "--threads", "2"))

        val seats = machine.fed.groupBy({ it.directory.parent.name }, { it.input.substringAfter("DIFF\n") })
        assertThat(seats).containsExactly("0", listOf("r1", "r3"), "1", listOf("r2"))
        assertThat(records(places.quality).map { it.need("run") }).containsExactlyElementsIn(runs)
    }

    @Test
    fun `diffs the to-do workspace against its first commit and includes files added by the session`() {
        val repo = temporary().resolve("repo")
        val machine = FakeMachine(repo.toString())
        machine.answer = { execute(it, null) }
        val git = { words: List<String> ->
            val command =
                listOf("git", "-C", repo.toString(), "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false") + words
            check(execute(command, null).status == 0) { command }
        }
        repo.file(".gitignore", "build/\n")
        repo.file("Old.kt", "val a = 1\n")
        git(listOf("init", "--quiet", "--initial-branch", "main"))
        git(listOf("add", "--all"))
        git(listOf("commit", "--quiet", "--message", "first"))
        repo.file("Old.kt", "val a = 2\n")
        git(listOf("commit", "--quiet", "--all", "--message", "the session's own"))
        repo.file("src/New.kt", "val b = 1\n")
        repo.file("build/out", "built\n")

        val diff = change(machine, repo)

        assertThat(diff).contains("-val a = 1\n+val a = 2\n")
        assertThat(diff).contains("new file mode")
        assertThat(diff).contains("src/New.kt")
        assertThat(diff).contains("+val b = 1\n")
        assertThat(diff).doesNotContain("build/out")
        assertThat(repo.resolve("src/New.kt").readText()).isEqualTo("val b = 1\n")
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

        assertThat(notes).containsExactly(
            "one apply r1",
            "one judge r1",
            "one revert r1",
            "one apply r2",
            "one apply r3",
            "one judge r3",
            "one revert r3",
        ).inOrder()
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

        assertThat(notes.filter { it.startsWith("one ") }).containsExactly(
            "one apply r1",
            "one judge r1",
            "one revert r1",
            "one apply r3",
            "one judge r3",
            "one revert r3",
        ).inOrder()
        assertThat(notes.filter { it.startsWith("two ") }).containsExactly(
            "two apply r2",
            "two judge r2",
            "two revert r2",
            "two apply r4",
            "two judge r4",
            "two revert r4",
        ).inOrder()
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

        assertThat(result.stdout.lines().take(2)).containsExactly(
            "FAILED r1: no JSON object in the reply: I cannot score this.",
            "FAILED r2: score out of range: ${json(SCORES.replace("\"idiom\": 3", "\"idiom\": 6"))}",
        ).inOrder()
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
        assertThat(
            machine.ran.map {
                it.drop(3).take(2)
            }
        ).containsExactly(listOf("apply", "--whitespace=nowarn"), listOf("apply", "-R")).inOrder()
    }

    @Test
    fun `groups first-pass quality scores by model with one row per arm for each model`() {
        val report = qualityReport(SESSIONS.map { json(it) }, GRADES.map { json(it) }, ::label)

        assertThat(report).isEqualTo(TABLE)
    }

    @Test
    fun `reports disagreement between passes for sessions graded twice`() {
        val report = qualityReport(SESSIONS.map { json(it) }, (GRADES + AGAIN).map { json(it) }, ::label)

        assertThat(report).isEqualTo(TABLE + DISAGREEMENT)
    }

    @Test
    fun `omits the quality table if there are no first-pass grades`() {
        assertThat(qualityReport(SESSIONS.map { json(it) }, AGAIN.map { json(it) }, ::label)).isEmpty()
        assertThat(qualityReport(SESSIONS.map { json(it) }, emptyList(), ::label)).isEmpty()
    }

    @Test
    fun `appends the quality table to reports when grades accompany the results`() {
        val home = temporary()
        val row =
            """{"run":"r1","task":"rename","level":"easy","harness":"claude","model":"claude-m","arm":"on","seconds":100.5,"cost_usd":0.125,""" +
                """"tokens":{},"turns":3,"gradle_runs":1,"gradle_seconds":20.5,"check_passes":true,"accepted":true,"tests_added":2}"""
        val table = "| with | 100.0 | 5.00 | 5.00 | 5.00 | 5.00 | 5.00 | 5.00 | 1 | 0 |\n"
        home.file("checkout/evals/var/results.jsonl", row)
        home.file("checkout/evals/var/quality.jsonl", GRADES.first())
        val project = project(home, "")
        project.variable.file("results.jsonl", row.replace("r1", "r-1"))
        project.variable.file("quality.jsonl", GRADES.first().replace("r1", "r-1"))
        val program = evals(FakeMachine(home.toString()), places(home))

        val todo = program.test(listOf("report"))
        val large = program.test(listOf("project", "report", "--project", project.file.toString()))

        assertThat(todo.stdout).contains("1 sessions, \$0.12 in all where the cost is known.\n\nQuality of each change")
        assertThat(todo.stdout).endsWith("| claude, claude-m $table")
        assertThat(large.stdout).contains("1 sessions, \$0.12 in all.\n\nQuality of each change")
        assertThat(large.stdout).endsWith("| m $table")
    }
}
