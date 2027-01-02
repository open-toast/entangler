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
import com.google.common.truth.Truth.assertWithMessage
import com.toasttab.entangler.analyzer.api.Build
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.tool.Rewrite
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.spotless.SpotlessAnalyzer
import com.toasttab.entangler.analyzer.spotless.editorConfigs
import com.toasttab.entangler.analyzer.spotless.settings.SpotlessSettings
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Year
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private val LONG_LINE = "val text = \"${"a".repeat(60)}\"\n"
private const val CONFLICTED = "<<<<<<< ours\nval one = 1\n=======\nval one = 2\n>>>>>>> theirs\n"
private const val LIB = "/gone/modules-2/files-2.1/com.diffplug.spotless/spotless-lib/4.12.0/0a/spotless-lib-4.12.0.jar"

private class SyncedFormats(
    directory: Path
) {
    val formatted: FormattedRepository by lazy { FormattedRepository(FormattedBuild(directory.resolve("formatted"), RULES)) }
    val analyzer: SpotlessAnalyzer by lazy { SpotlessAnalyzer(formatted.host) }
}

private lateinit var syncedFormats: SyncedFormats

private val formatted: FormattedRepository
    get() = syncedFormats.formatted

private val analyzer: SpotlessAnalyzer
    get() = syncedFormats.analyzer

private fun plan(relPath: String, content: String, checkout: Worktree = formatted.worktree): Plan =
    analyzer.plan(formatted.target(checkout, relPath, content))

private fun findings(relPath: String, content: String, checkout: Worktree = formatted.worktree): List<Finding> =
    assertInstanceOf(Plan.Run::class.java, plan(relPath, content, checkout))
        .body()
        .also {
            assertWithMessage(it.note).that(it.outcome).isEqualTo(Outcome.OK)
        }
        .findings

private fun formatted(relPath: String, content: String): Formatting.Done =
    assertInstanceOf(Formatting.Done::class.java, analyzer.format(formatted.target(formatted.worktree, relPath, content)))

private fun synced(directory: Path, lib: String, format: String, state: String): SyncedEngine {
    val rootProject = """{"path": ":", "dir": "", "sections": {"spotless": {"lib": ["$lib"], "formats": [$format]}}}"""
    return SyncedEngine(directory, rootProject, """{"path": ":app", "dir": "app"}""", mapOf("held" to state))
}

private fun reported(directory: Path, lib: String, format: String, state: String): Plan {
    val engine = synced(directory, lib, format, state)
    return SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n"))
}

private const val NO_FILES = """{"bytes": "", "local": [], "fetched": []}"""

private fun skipReason(directory: Path, lib: String, format: String, state: String): String =
    assertInstanceOf(Plan.Skip::class.java, reported(directory, lib, format, state)).reason

private fun format(more: String): String =
    """{"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["src/**/*.kt"]}], $more}"""

class SpotlessAnalyzerTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `skips any file when git cannot list builds`() {
        val plans = unlisted(temporary, listOf("src/A.kt", "README.md"), ::SpotlessAnalyzer)

        assertThat(plans).containsExactly(UNLISTED, UNLISTED).inOrder()
    }

    @Test
    fun `cannot check a format when git lacks its ratchet commit, just like the Spotless task`() {
        val reason =
            skipReason(temporary, "lib.jar", format(""""ratchet": "origin/gone", "steps": [{"name": "ktlint", "state": "held"}]"""), NO_FILES)

        assertThat(reason).isEqualTo("the build has Spotless ratchet from origin/gone, which git does not have here, so Spotless's tasks fail")
    }

    @Test
    fun `reports the first difference for files Spotless would change and nothing for formatted files`() {
        val rewrite = "Spotless's ktlint would rewrite this file, starting at this line, which would read: val two = 2"

        val tidy = findings("src/main/kotlin/Tidy.kt", "val one = 1\nval two = 2\n")
        val spaced = findings("src/main/kotlin/Spaced.kt", "val one = 1\nval  two = 2\n")

        assertThat(tidy).isEmpty()
        assertThat(spaced).containsExactly(Finding("spotless", "format", rewrite, 2, 0))
    }

    @Test
    fun `reports unfixable violations by rule name using the build's property override`() {
        val tooLong = Finding("spotless", "standard:max-line-length", "Exceeded max line length (40)", 1, 0)

        assertThat(findings("src/main/kotlin/Long.kt", LONG_LINE)).containsExactly(tooLong)
    }

    @Test
    fun `applies Spotless edits unless the step reports an issue it can't fix, then skips that step's edits`() {
        val corrected = formatted("src/main/kotlin/Spaced.kt", "val  one = 1\n")
        val reported = formatted("src/main/kotlin/SpacedAndLong.kt", "val  one = 1\n$LONG_LINE")

        assertThat(corrected.content).isEqualTo("val one = 1\n")
        assertThat(corrected.uncorrected).isEmpty()
        assertThat(reported.content).isEqualTo("val  one = 1\n$LONG_LINE")
        assertThat(reported.uncorrectedLines())
            .containsExactly("standard:max-line-length: Exceeded max line length (40)", "  ${LONG_LINE.trim()}")
            .inOrder()
    }

    @Test
    fun `also trims trailing whitespace and adds a final newline`() {
        val rewrite = "Spotless's trimTrailingWhitespace, endWithNewline would rewrite this file, starting at this line, which would read: one"

        assertThat(findings("notes/a.txt", "one  \ntwo").map { it.message }).containsExactly(rewrite)
        assertThat(formatted("notes/a.txt", "one  \ntwo").content).isEqualTo("one\ntwo\n")
    }

    @Test
    fun `adds missing license headers and preserves the year in existing headers`() {
        val header = HEADER.replace("\$YEAR", Year.now().toString())
        val step = "com.diffplug.spotless.generic.LicenseHeaderStep"
        val rewrite = "Spotless's $step would rewrite this file, starting at this line, which would read: ${header.trim()}"

        assertThat(findings("licensed/a.txt", "text\n").map { it.message }).containsExactly(rewrite)
        assertThat(formatted("licensed/a.txt", "text\n").content).isEqualTo("${header}text\n")
        assertThat(findings("licensed/b.txt", "# Copyright (c) 2020 Example\ntext\n")).isEmpty()
    }

    @Test
    fun `fails analysis when a step cannot process the content`() {
        val analysis = assertInstanceOf(Plan.Run::class.java, plan("src/main/kotlin/Conflicted.kt", CONFLICTED)).body()

        assertThat(analysis.outcome).isEqualTo(Outcome.FAILED)
        assertThat(analysis.findings).isEmpty()
        assertThat(analysis.note).startsWith("Spotless's ktlint step could not work on the file: ")
    }

    @Test
    fun `uses the other checkout's editorconfig with the rule set built in the first checkout`() {
        val linked = formatted.linked(temporary.resolve("linked"))
        linked.root.resolve(".editorconfig").writeText("root = true\n")

        assertThat(findings("src/main/kotlin/Wrong.kt", "class Other\n")).isEmpty()
        assertThat(findings("src/main/kotlin/Wrong.kt", "class Other\n", linked).map { it.rule }).containsExactly("standard:filename")
    }

    @Test
    fun `reloads editorconfig in the file's directory when added or changed`() {
        val nested = formatted.worktree.root.resolve("src/main/kotlin/nested").createDirectories().resolve(".editorconfig")
        val before = assertInstanceOf(Plan.Run::class.java, plan("src/main/kotlin/nested/Wrong.kt", "class Other\n"))
        val without = findings("src/main/kotlin/nested/Wrong.kt", "class Other\n")

        nested.writeText("[*.kt]\nktlint_standard_filename = enabled\n")
        val after = assertInstanceOf(Plan.Run::class.java, plan("src/main/kotlin/nested/Wrong.kt", "class Other\n"))
        val enabled = findings("src/main/kotlin/nested/Wrong.kt", "class Other\n")
        nested.writeText("[*.kt]\nktlint_standard_filename = disabled\n")
        val disabled = findings("src/main/kotlin/nested/Wrong.kt", "class Other\n")

        assertThat(without).isEmpty()
        assertThat(after.fingerprint).isNotEqualTo(before.fingerprint)
        assertThat(enabled.map { it.rule }).containsExactly("standard:filename")
        assertThat(disabled).isEmpty()
    }

    @Test
    fun `reloads the step's editorconfig when it changes`() {
        val linked = formatted.linked(temporary.resolve("linked"))
        linked.root.resolve(".editorconfig").writeText("root = true\n")
        val enabled = findings("src/main/kotlin/Wrong.kt", "class Other\n", linked)

        linked.root.resolve(".editorconfig").writeText("root = true\n\n[*.kt]\nktlint_standard_filename = disabled\n")
        val disabled = findings("src/main/kotlin/Wrong.kt", "class Other\n", linked)

        assertThat(enabled.map { it.rule }).containsExactly("standard:filename")
        assertThat(disabled).isEmpty()
    }

    @Test
    fun `checks for editorconfig in the file's directory and its parents`() {
        val configs = editorConfigs(Path.of("/checkout/app/src/A.kt")).map { it.toString() }

        assertThat(configs)
            .containsExactly("/checkout/app/src/.editorconfig", "/checkout/app/.editorconfig", "/checkout/.editorconfig", "/.editorconfig")
            .inOrder()
    }

    @Test
    fun `skips files no Spotless format targets`() {
        assertThat(plan("docs/Sample.kt", "val one = 1\n")).isEqualTo(Plan.NotApplicable)
    }

    @Test
    fun `skips Spotless and identifies the missing jar Gradle fetched`() {
        val steps = format(""""steps": [{"name": "ktlint", "state": "held"}]""")
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()

        val step =
            skipReason(temporary.resolve("step"), there, steps, """{"bytes": "", "local": [], "fetched": ["/gone/ktlint-cli-1.8.0.jar"]}""")
        val lib = skipReason(temporary.resolve("lib"), LIB, steps, """{"bytes": "", "local": [], "fetched": []}""")

        assertThat(step).isEqualTo("ktlint-cli-1.8.0.jar that Gradle fetched for Spotless is gone: run bin/entangle sync")
        assertThat(lib).isEqualTo("spotless-lib-4.12.0.jar that Gradle fetched for Spotless is gone: run bin/entangle sync")
    }

    @Test
    fun `reports that Spotless skipped analysis because no worktree built the local rule jar`() {
        val steps = format(""""steps": [{"name": "ktlint", "state": "held"}]""")
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()

        val reason =
            skipReason(
                temporary.resolve("reason"),
                there,
                steps,
                """{"bytes": "", "local": [".editorconfig", "rules/build/libs/rules.jar"], "fetched": []}""",
            )

        assertThat(reason).isEqualTo("no worktree has built rules/build/libs/rules.jar (the sync named no task that builds it)")
    }

    @Test
    fun `reports an incomplete local rule jar as the reason Spotless skipped the run`() {
        val steps = format(""""steps": [{"name": "ktlint", "state": "held"}]""")
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()
        val engine =
            synced(temporary.resolve("engine"), there, steps, """{"bytes": "", "local": ["rules/build/libs/rules.jar"], "fetched": []}""")
        val jar = jarOf(engine.synced.main.resolve("rules/build/libs/rules.jar").also { it.parent.createDirectories() }, "a rule")

        val whole = SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n"))
        jar.writeBytes(jar.readBytes().let { it.copyOf(it.size / 2) })
        val partial = SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n")) as Plan.Skip

        assertThat(whole).isInstanceOf(Plan.Run::class.java)
        assertThat(partial.reason)
            .isEqualTo("rules/build/libs/rules.jar is not a whole jar, as while its build writes it: check the file again once it is built")
    }

    @Test
    fun `skips Spotless and names the format sync couldn't read`() {
        val unable = "no repository holds com.example:rules:1.0"

        val reason = skipReason(temporary, LIB, format(""""steps": [], "unable": "$unable""""), """{"bytes": "", "local": [], "fetched": []}""")

        assertThat(reason).isEqualTo("the last sync could not read the steps of Spotless's kotlin format: $unable")
    }

    @Test
    fun `skips Spotless for a step missing from the synced model or a non-UTF-8 format`() {
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()
        val absent = format(""""steps": [{"name": "ktlint", "state": "absent"}]""")
        val latin = format(""""steps": []""").replace("UTF-8", "ISO-8859-1")

        assertThat(
            skipReason(temporary.resolve("absent"), there, absent, NO_FILES)
        ).isEqualTo("the synced model does not hold the Spotless step absent: run bin/entangle sync")
        assertThat(skipReason(temporary.resolve("latin"), there, latin, NO_FILES))
            .isEqualTo("Spotless reads the files of its kotlin format as ISO-8859-1, and files are read as UTF-8 here")
    }

    @Test
    fun `skips Spotless if its tool is missing from the installation`() {
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()
        val engine = synced(temporary.resolve("engine"), there, format(""""steps": [{"name": "ktlint", "state": "held"}]"""), NO_FILES)
        engine.synced.home.tools.resolve("analyzer-spotless-tool.jar").deleteExisting()

        val plan = SpotlessAnalyzer(engine.host).plan(engine.target("src/A.kt", "class A\n"))

        assertThat(assertInstanceOf(Plan.Skip::class.java, plan).reason).isEqualTo("the Spotless tool half is not built")
    }

    @Test
    fun `uses the build's line endings and reports when only line endings would change`() {
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()
        val steps = """"steps": [{"name": "endWithNewline", "state": "held"}]"""
        val endings =
            listOf("MAC_CLASSIC" to "\r", "WINDOWS" to "\r\n", "UNIX" to "\n").map { (named, _) ->
                val engine = synced(temporary.resolve(named), there, format(steps).replace("UNIX", named), NO_FILES)
                val tools = ScriptedTools<SpotlessSettings>(kept = 0)
                tools.reply = { request ->
                    val rewrite = Rewrite(request.content.replace("\n", request.settings.ending), emptyList())
                    ToolReply(ToolOutcome.TOLD, null, emptyList(), emptyList(), rewrite, false)
                }
                val analyzer = SpotlessAnalyzer(SteeredHost(engine.host, SteeredBuild(engine.host.build), tools))
                val verdict = assertInstanceOf(Plan.Run::class.java, analyzer.plan(engine.target("src/A.kt", "class A\n"))).body()
                tools.requests.single().settings.ending to verdict.findings.map { it.message }
            }

        assertThat(endings)
            .containsExactly(
                "\r" to listOf("Spotless would change the line endings of this file"),
                "\r\n" to listOf("Spotless would change the line endings of this file"),
                "\n" to emptyList<String>(),
            )
            .inOrder()
    }

    @Test
    fun `unreadable steps fail the run with the tool's reason and leave Spotless unable to format`() {
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()
        val engine = synced(temporary.resolve("engine"), there, format(""""steps": [{"name": "ktlint", "state": "held"}]"""), NO_FILES)
        val tools = ScriptedTools<SpotlessSettings>(kept = 0)
        tools.reply = { ToolReply(ToolOutcome.UNABLE, "ktlint: no such class", emptyList(), emptyList(), null, false) }
        val analyzer = SpotlessAnalyzer(SteeredHost(engine.host, SteeredBuild(engine.host.build), tools))
        val target = engine.target("src/A.kt", "class A\n")

        val verdict = assertInstanceOf(Plan.Run::class.java, analyzer.plan(target)).body()
        val formatting = assertInstanceOf(Formatting.Unable::class.java, analyzer.format(target))

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("Spotless's kotlin format could not be read: ktlint: no such class")
        assertThat(formatting.reason).isEqualTo("Spotless's kotlin format could not be read: ktlint: no such class")
    }

    @Test
    fun `Spotless declines files no format covers and explains why it cannot format skipped files`() {
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()
        val engine = synced(temporary.resolve("engine"), there, format(""""steps": [{"name": "ktlint", "state": "absent"}]"""), NO_FILES)
        val analyzer = SpotlessAnalyzer(engine.host)

        val uncovered = analyzer.format(engine.target("docs/A.kt", "class A\n"))
        val skipped = assertInstanceOf(Formatting.Unable::class.java, analyzer.format(engine.target("src/A.kt", "class A\n")))

        assertThat(uncovered).isEqualTo(Formatting.NotCovered)
        assertThat(skipped.reason).isEqualTo("the synced model does not hold the Spotless step absent: run bin/entangle sync")
    }

    @Test
    fun `a file with no matching format waits for a stale build to sync and is uncovered otherwise`() {
        val there = temporary.resolve("spotless-lib.jar").createFile().toString()
        val formats = format(""""steps": []""")
        val rootProject = """{"path": ":", "dir": "", "sections": {"spotless": {"lib": ["$there"], "formats": [$formats]}}}"""
        val stale = """{"path": ":app", "dir": "app", "script": "app/build.gradle.kts", "scriptHash": "0"}"""
        val waits =
            "a build script changed since the build was synced: whether a Spotless format covers the file is known once it is " +
                "synced again"
        val current = SyncedEngine(temporary.resolve("current"), rootProject, """{"path": ":app", "dir": "app"}""")
        val engine = SyncedEngine(temporary.resolve("engine"), rootProject, stale, runner = SyncedOnce())
        engine.synced.main.resolve("app/build.gradle.kts").writeText("plugins {}\n")
        val read =
            object : Build by engine.host.build {
                override fun standingSync(checkout: Checkout, relPath: String): String =
                    "left as it is"
            }
        val settled =
            object : Host by engine.host {
                override val build = read
            }
        val added = "app/notes/a.md"

        val synced = SpotlessAnalyzer(current.host).plan(current.target(added, ""))
        val waiting = assertInstanceOf(Plan.Skip::class.java, SpotlessAnalyzer(engine.host).plan(engine.target(added, "")))
        val formatting = assertInstanceOf(Formatting.Unable::class.java, SpotlessAnalyzer(engine.host).format(engine.target(added, "")))
        val left = SpotlessAnalyzer(settled).plan(engine.target(added, ""))

        assertThat(synced).isEqualTo(Plan.NotApplicable)
        assertThat(waiting.reason).isEqualTo(waits)
        assertThat(waiting.sync).isTrue()
        assertThat(formatting.reason).isEqualTo(waits)
        assertThat(left).isEqualTo(Plan.NotApplicable)
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun prepare() {
            syncedFormats = SyncedFormats(shared)
        }
    }
}
