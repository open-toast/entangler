package com.toasttab.entangler

import com.toasttab.entangler.engine.Formatting
import com.toasttab.entangler.engine.KtlintAnalyzer
import com.toasttab.entangler.engine.Plan
import java.nio.file.Files
import java.util.jar.JarOutputStream
import kotlin.io.path.outputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

private val KTLINT: String = System.getProperty("entangler.ktlint")
private val LONG_LINE = "val text = \"${"a".repeat(60)}\"\n"

private fun project(path: String, dir: String, rules: String = "[]", overrides: String = "{}"): String =
    """{"path": "$path", "dir": "$dir", "ktlint": {"version": "$KTLINT", "rules": $rules, "overrides": $overrides, "targets": [{"path": "$dir", "includes": ["src/**/*.kt"]}]}}"""

private fun engine(rules: String = "[]", overrides: String = "{}"): SyncedEngine =
    SyncedEngine(project(":", "", rules, overrides), project(":app", "app"))

private fun plan(engine: SyncedEngine, relPath: String, content: String): Plan =
    KtlintAnalyzer(engine.host).plan(engine.target(relPath, content))

private fun rules(engine: SyncedEngine, relPath: String, content: String): List<String> =
    assertIs<Plan.Run>(plan(engine, relPath, content)).body().findings.map { it.rule }

class KtlintAnalyzerTest {
    @Test
    fun `ktlint reports violations based on each project's overrides`() {
        val engine = engine(overrides = """{"max_line_length": "40"}""")

        assertEquals(listOf("standard:max-line-length"), rules(engine, "src/Long.kt", LONG_LINE))
        assertEquals(emptyList(), rules(engine, "app/src/Long.kt", LONG_LINE))
    }

    @Test
    fun `reports the line of each error formatting cannot fix`() {
        val engine = engine(overrides = """{"max_line_length": "40"}""")

        val done = assertIs<Formatting.Done>(KtlintAnalyzer(engine.host).format(engine.target("src/Long.kt", "val  one = 1\n$LONG_LINE")))

        assertEquals(listOf("standard:max-line-length: Exceeded max line length (40)", "  ${LONG_LINE.trim()}"), done.uncorrectedLines())
        assertEquals("val one = 1\n$LONG_LINE", done.content)
    }

    @Test
    fun `loads the rule set from the path Gradle resolved`() {
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("rules-1.0.jar")
        JarOutputStream(fetched.outputStream()).close()

        assertEquals(emptyList(), rules(engine(rules = """["$fetched"]"""), "src/Short.kt", "val text = \"a\"\n"))
    }

    @Test
    fun `explains why ktlint skips files when a rule set is missing or unresolved`() {
        val gone = assertIs<Plan.Skip>(plan(engine(rules = """["/gone/rules-1.0.jar"]"""), "src/Long.kt", LONG_LINE))
        val unfetched = assertIs<Plan.Skip>(plan(engine(rules = """["com.example:rules:1.0"]"""), "src/Long.kt", LONG_LINE))

        assertEquals("the ktlint rule set rules-1.0.jar that Gradle fetched is gone: run bin/entangle sync", gone.reason)
        assertEquals("Gradle could not fetch the ktlint rule set com.example:rules:1.0 at the last sync", unfetched.reason)
    }
}
