package com.toasttab.entangler

import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.Formatting
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.Plan
import com.toasttab.entangler.engine.SpotlessAnalyzer
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val LONG_LINE = "val text = \"${"a".repeat(60)}\"\n"
private const val CONFLICTED = "<<<<<<< ours\nval one = 1\n=======\nval one = 2\n>>>>>>> theirs\n"
private const val LIB = "/gone/modules-2/files-2.1/com.diffplug.spotless/spotless-lib/4.12.0/0a/spotless-lib-4.12.0.jar"

private val analyzer: SpotlessAnalyzer by lazy { SpotlessAnalyzer(formatted.host) }

private fun plan(relPath: String, content: String, checkout: Worktree = formatted.worktree): Plan =
    analyzer.plan(formatted.target(checkout, relPath, content))

private fun findings(relPath: String, content: String, checkout: Worktree = formatted.worktree): List<Finding> =
    assertIs<Plan.Run>(plan(relPath, content, checkout)).body().also { assertEquals(Outcome.OK, it.outcome, it.note) }.findings

private fun formatted(relPath: String, content: String): Formatting.Done =
    assertIs<Formatting.Done>(analyzer.format(formatted.target(formatted.worktree, relPath, content)))

private fun reported(lib: String, format: String, state: String): Plan {
    val rootProject = """{"path": ":", "dir": "", "spotless": {"lib": ["$lib"], "formats": [$format]}}"""
    val engine = SyncedEngine(rootProject, """{"path": ":app", "dir": "app"}""", mapOf("held" to state))
    return SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n"))
}

private fun format(more: String): String =
    """{"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["src/**/*.kt"]}], $more}"""

class SpotlessAnalyzerTest {
    @Test
    fun `reports the first difference for files Spotless would change and nothing for formatted files`() {
        assertEquals(emptyList(), findings("src/main/kotlin/Tidy.kt", "val one = 1\nval two = 2\n"))
        assertEquals(
            listOf(
                Finding(
                    "spotless",
                    "format",
                    "Spotless's ktlint would rewrite this file, starting at this line, which would read: val two = 2",
                    2,
                    0
                )
            ),
            findings("src/main/kotlin/Spaced.kt", "val one = 1\nval  two = 2\n")
        )
    }

    @Test
    fun `reports unfixable violations by rule name using the build's property override`() {
        assertEquals(
            listOf(Finding("spotless", "standard:max-line-length", "Exceeded max line length (40)", 1, 0)),
            findings("src/main/kotlin/Long.kt", LONG_LINE)
        )
    }

    @Test
    fun `applies Spotless edits unless the step reports an issue it can't fix, then skips that step's edits`() {
        val corrected = formatted("src/main/kotlin/Spaced.kt", "val  one = 1\n")
        val reported = formatted("src/main/kotlin/SpacedAndLong.kt", "val  one = 1\n$LONG_LINE")

        assertEquals("val one = 1\n", corrected.content)
        assertEquals(emptyList(), corrected.uncorrected)
        assertEquals("val  one = 1\n$LONG_LINE", reported.content)
        assertEquals(listOf("standard:max-line-length: Exceeded max line length (40)", "  ${LONG_LINE.trim()}"), reported.uncorrectedLines())
    }

    @Test
    fun `also trims trailing whitespace and adds a final newline`() {
        val finding = findings("notes/a.txt", "one  \ntwo").single()

        assertEquals(
            "Spotless's trimTrailingWhitespace, endWithNewline would rewrite this file, starting at this line, which would read: one",
            finding.message
        )
        assertEquals("one\ntwo\n", formatted("notes/a.txt", "one  \ntwo").content)
    }

    @Test
    fun `fails analysis when a step cannot process the content`() {
        val analysis = assertIs<Plan.Run>(plan("src/main/kotlin/Conflicted.kt", CONFLICTED)).body()

        assertEquals(Outcome.FAILED, analysis.outcome)
        assertEquals(emptyList(), analysis.findings)
        assertTrue(analysis.note!!.startsWith("Spotless's ktlint step could not work on the file: "), analysis.note)
    }

    @Test
    fun `uses the other checkout's editorconfig with the rule set built in the first checkout`() {
        val linked = formatted.linked()
        linked.root.resolve(".editorconfig").writeText("root = true\n")

        assertEquals(emptyList(), findings("src/main/kotlin/Wrong.kt", "class Other\n"))
        assertEquals(listOf("standard:filename"), findings("src/main/kotlin/Wrong.kt", "class Other\n", linked).map { it.rule })
    }

    @Test
    fun `skips files no Spotless format targets`() {
        assertIs<Plan.NotApplicable>(plan("docs/Sample.kt", "val one = 1\n"))
    }

    @Test
    fun `skips Spotless and identifies the missing jar Gradle fetched`() {
        val steps = format(""""steps": [{"name": "ktlint", "state": "held"}]""")
        val there = Files.createTempFile("spotless-lib", ".jar").toString()

        val step = assertIs<Plan.Skip>(reported(there, steps, """{"bytes": "", "local": [], "fetched": ["/gone/ktlint-cli-1.8.0.jar"]}"""))
        val lib = assertIs<Plan.Skip>(reported(LIB, steps, """{"bytes": "", "local": [], "fetched": []}"""))

        assertEquals("ktlint-cli-1.8.0.jar that Gradle fetched for Spotless is gone: run bin/entangle sync", step.reason)
        assertEquals("spotless-lib-4.12.0.jar that Gradle fetched for Spotless is gone: run bin/entangle sync", lib.reason)
    }

    @Test
    fun `skips Spotless and names the format sync couldn't read`() {
        val unread = format(""""steps": [], "unable": "no repository holds com.example:rules:1.0"""")

        val skipped = assertIs<Plan.Skip>(reported(LIB, unread, """{"bytes": "", "local": [], "fetched": []}"""))

        assertEquals(
            "the last sync could not read the steps of Spotless's kotlin format: no repository holds com.example:rules:1.0",
            skipped.reason
        )
    }
}
