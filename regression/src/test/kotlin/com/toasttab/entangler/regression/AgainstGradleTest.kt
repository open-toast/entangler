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

package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val SOURCES = "app/src/main/kotlin/com/example/todo"
private const val SCRATCH = "$SOURCES/EntanglerRegression.kt"
private const val NEIGHBOR = "$SOURCES/TaskFormatter.kt"
private const val TEST_SCRATCH = "app/src/test/kotlin/com/example/todo/EntanglerRegressionTest.kt"
private const val SCRIPT = "app/build.gradle.kts"
private const val GRADLE_PRINTED = "FAILURE: Build failed with an exception.\n3 tasks failed"
private val UNDOCUMENTED = Finding("UndocumentedPublicClass", 3, 7)
private val SAFE_CALL = Finding("UnnecessarySafeCall", 6, 42)
private val NEW_API = Finding("NewApi", 4, 38)
private val NO_STRING = Finding("ResourceType", 8, 60)
private val NO_FRAGMENT = Finding("ValidFragment", 9, 7)
private val TOO_FEW = Finding("StringFormatMatches", 12, 77)
private val NO_SUCH_KIND = Finding("WrongConstant", 15, 77)
private val NO_SUCH_VIEW = Finding("MissingInflatedId", 15, 38)
private val OLD_DEPENDENCY = Finding("GradleDependency", 12, 5)
private val MAGIC = Finding("MagicNumber", 9, 20)
private const val LAYOUT = "app/src/main/res/layout/entangler_regression.xml"
private const val WIDE = "app/src/main/res/layout-land/entangler_regression.xml"
private const val ALONE = "app/src/main/res/layout-land/entangler_regression_alone.xml"
private const val IDS = "app/src/main/res/layout/entangler_regression_ids.xml"
private val CHECKED_LAYOUTS = listOf(WIDE, ALONE, LAYOUT, IDS)
private val NO_SIBLING = Finding("NotSibling", 9, 9)
private val UNKNOWN = Finding("UnknownId", 14, 9)
private val UNDESCRIBED = Finding("ContentDescription", 7, 6)
private val TWICE = Finding("DuplicateIds", 13, 9)
private val HARDCODED = Finding("HardcodedText", 17, 9)
private val NO_DEFAULT = Finding("MissingDefaultResource", 2, 2)
private const val GIVEN_FAILED =
    "FAIL  and both report StringFormatMatches in the scratch file that uses the module's resources and a library's annotations"
private const val LATE_FAILED =
    "FAIL  lint reports what Gradle's lintDebug does in the scratch file among the tests that uses the module's resources"
private const val FIXTURE_FAILED = "FAIL  lint reports what Gradle's lintDebug does in the scratch file among the test fixtures"
private val OUTSIDE = Finding(Scratch.ORIGIN_RULE, Scratch.ORIGIN_LINE, 42)
private val INSIDE = Finding(Scratch.ORIGIN_RULE, 8, 43)
private const val ORIGIN_HELD =
    "ok    and both report RawCallOutsideSourceSet in the scratch file that calls a function of its own source set and one of " +
        "another module, for the second alone"
private val ORIGIN_FAILED = ORIGIN_HELD.replace("ok  ", "FAIL")
private val REPORTS =
    mapOf(
        "detekt" to "build/reports/detekt/detekt.xml",
        "detekt-tr" to "build/reports/detekt/debug.xml",
        "lint" to "build/reports/lint-results-debug.xml",
    )
private val FOUND =
    mapOf(
        "detekt" to mapOf(SCRATCH to setOf(UNDOCUMENTED)),
        "detekt-tr" to mapOf(SCRATCH to setOf(UNDOCUMENTED, SAFE_CALL), Scratch.ORIGIN_RELATIVE to setOf(OUTSIDE)),
        "lint" to
            mapOf(
                SCRATCH to setOf(NEW_API),
                Scratch.REFERENCE_RELATIVE to setOf(NO_STRING),
                Scratch.SIBLINGS_RELATIVE to setOf(NO_FRAGMENT),
                Scratch.GIVEN_RELATIVE to setOf(TOO_FEW, NO_SUCH_KIND),
                TEST_SCRATCH to setOf(NEW_API),
                Scratch.LATE_RELATIVE to setOf(NO_SUCH_VIEW),
                SCRIPT to setOf(OLD_DEPENDENCY),
                LAYOUT to setOf(UNDESCRIBED, TWICE, HARDCODED),
                ALONE to setOf(NO_DEFAULT),
                IDS to setOf(NO_SIBLING, UNKNOWN),
            ),
    )
private val HELD =
    listOf(
        "ok    Gradle's detekt wrote its report",
        "ok    Gradle's detektDebug wrote its report",
        "ok    Gradle's lintDebug wrote its report",
        "ok    detekt reports what Gradle's detekt does in each of the module's 6 files",
        "ok    detekt-tr reports what Gradle's detektDebug does in each of the module's 6 files",
        "ok    lint reports what Gradle's lintDebug does in each of the module's 6 files",
        "ok    lint reports what Gradle's lintDebug does in the module's build script",
        "ok    lint reports what Gradle's lintDebug does in each of the module's 4 resource files",
        "ok    and both report UndocumentedPublicClass in the scratch file",
        "ok    and both report UnnecessarySafeCall in the scratch file",
        "ok    and both report NewApi in the scratch file",
        "ok    and both report NewApi in the scratch file among the tests",
        "ok    and both report ContentDescription in layout/entangler_regression.xml",
        "ok    and both report DuplicateIds in layout/entangler_regression.xml",
        "ok    and both report HardcodedText in layout/entangler_regression.xml",
        "ok    and both report MissingDefaultResource in layout-land/entangler_regression_alone.xml",
        "ok    and both report NotSibling in layout/entangler_regression_ids.xml",
        "ok    and both report UnknownId in layout/entangler_regression_ids.xml",
        "ok    and both report ResourceType in the scratch file that refers to its own property",
        "ok    and both report ValidFragment in the scratch file that extends a class of its own",
        "ok    and both report StringFormatMatches in the scratch file that uses the module's resources and a library's annotations",
        "ok    and both report WrongConstant in the scratch file that uses the module's resources and a library's annotations",
        "ok    lint reports what Gradle's lintDebug does in the scratch file among the tests that uses the module's resources",
        "ok    and both report MissingInflatedId in the scratch file among the tests that uses the module's resources",
        "ok    lint reports what Gradle's lintDebug does in the scratch file among the test fixtures",
        ORIGIN_HELD,
    )
private const val TYPED_FAILED = "FAIL  detekt-tr reports what Gradle's detektDebug does in each of the module's 6 files"
private const val RESOURCES_FAILED = "FAIL  lint reports what Gradle's lintDebug does in each of the module's 4 resource files"
private const val SCRIPT_FAILED = "FAIL  lint reports what Gradle's lintDebug does in the module's build script"
private const val FORMAT_HELD = "ok    the format command leaves an unformatted file as Gradle's spotlessApply does"
private const val FORMAT_FAILED = "FAIL  the format command leaves an unformatted file as Gradle's spotlessApply does"

private const val VARIANT = "$SOURCES/EntanglerRegressionVariant.kt"
private const val VARIANT_HELD =
    "ok    the worker says the file that uses what only debug has does not compile for release, as Gradle's compileReleaseKotlin does"
private const val UNBUILT_HELD =
    "ok    the worker says it has not checked the file that uses what only debug has for release while that is not compiled here"
private val VARIANT_FAILED = VARIANT_HELD.replace("ok  ", "FAIL")
private const val EDITED_HELD =
    "ok    the worker says after its build script gained a dependency, the file that uses that and what only debug has does not compile " +
        "for release, as Gradle's compileReleaseKotlin does"
private val EDITED_FAILED = EDITED_HELD.replace("ok  ", "FAIL")

private const val TOLD =
    "$VARIANT\n  detekt-tr  OK        31.0 ms   \n" +
        "    3:25 UNRESOLVED_REFERENCE: does not compile for release: Unresolved reference 'debugtools'.\n" +
        "    8:26 UNRESOLVED_REFERENCE: does not compile for release: Unresolved reference 'Probe'.\n" +
        "  detekt     OK        2.0 ms    \n"

private const val FAILED =
    "e: file://FILE:3:25 Unresolved reference 'debugtools'.\ne: file://FILE:8:26 Unresolved reference 'Probe'.\n" +
        "e: file:///elsewhere/Other.kt:1:1 Unresolved reference 'other'.\n\nFAILURE: Build failed with an exception.\n"

private typealias Findings = Map<String, Map<String, Set<Finding>>>

private fun Findings.with(analyzer: String, file: String, vararg findings: Finding): Findings =
    this + (analyzer to getValue(analyzer) + (file to findings.toSet()))

private fun detektXml(worktree: Path, files: Map<String, Set<Finding>>): String =
    files.entries.joinToString("\n", "<checkstyle version=\"4.3\">\n", "\n</checkstyle>\n") { (file, findings) ->
        findings.joinToString("\n", "<file name=\"${worktree.resolve(file)}\">\n", "\n</file>") {
            """<error line="${it.line}" column="${it.column}" severity="error" message="Text." source="detekt.${it.rule}" />"""
        }
    }

private fun lintXml(files: Map<String, Set<Finding>>): String =
    files.entries.joinToString("\n", "<issues format=\"6\">\n", "\n</issues>\n") { (file, findings) ->
        findings.joinToString("\n") {
            """<issue id="${it.rule}" severity="Error" message="Text."><location file="${file.removePrefix("app/")}" """ +
                """line="${it.line}" column="${it.column}"/></issue>"""
        }
    }

private fun wrapper(worktree: Path, script: String): Path {
    worktree.resolve("gradlew").also { it.writeText("#!/bin/sh\n$script\n") }.toFile().setExecutable(true)
    return worktree
}

private class Module(
    val worktree: Path
) {
    val scratch: Path = worktree.resolve(SCRATCH)
    val printed = mutableListOf<String>()
    val launched = mutableListOf<List<String>>()
    val tasks = mutableListOf<List<String>>()
    val formatting = mutableListOf<String>()

    val scripts = mutableListOf<String>()
    private var asked = worktree.resolve(VARIANT)
    var gradleFound = FOUND
    var workerFound = FOUND
    var unwritten = emptySet<String>()
    var outcomes = emptyMap<String, String>()
    var unsaid = emptySet<String>()
    var workerFormats = Scratch.CLEAN
    var gradleFormats = Scratch.CLEAN
    var workerTells = TOLD
    var gradleFails = FAILED
    val comparison = GradleComparison(Checks(printed::add), worktree, ::launch, ::gradle, ::fail)

    init {
        val layouts = Scratch.LAYOUTS.toList() + ("app/src/main/res/drawable-hdpi/icon.png" to "")
        (
            listOf(
                SCRATCH to Scratch.TYPED_PROBLEMS,
                Scratch.REFERENCE_RELATIVE to Scratch.REFERENCE,
                Scratch.SIBLINGS_RELATIVE to Scratch.SIBLINGS,
                Scratch.GIVEN_RELATIVE to Scratch.GIVEN,
                Scratch.ORIGIN_RELATIVE to Scratch.ORIGIN,
                Scratch.FIXTURE_RELATIVE to Scratch.FIXTURE,
                Scratch.LATE_RELATIVE to Scratch.LATE,
                NEIGHBOR to "",
                TEST_SCRATCH to Scratch.PROBLEMS,
                SCRIPT to "",
                "$SOURCES/notes.txt" to ""
            ) +
                layouts
            )
            .forEach { (file, content) -> worktree.resolve(file).also { it.parent.createDirectories() }.writeText(content) }
    }

    fun report(analyzer: String): Path =
        worktree.resolve("app").resolve(REPORTS.getValue(analyzer))

    fun failed(): List<String> =
        printed.filter { it.startsWith("FAIL") }

    private fun fail(names: List<String>): String {
        tasks += names
        return gradleFails.replace("FILE", asked.toString())
    }

    private fun launch(words: List<String>): String {
        launched += words
        if (words.last().endsWith(VARIANT) || words.last().endsWith(Scratch.EDITED_RELATIVE)) {
            asked = Path.of(words.last())
            scripts += worktree.resolve(SCRIPT).readText()
            return workerTells
        }
        if (words.first() == "format") {
            Path.of(words[1]).writeText(workerFormats)
            return "formatted ${words[1]}\n"
        }
        return words.drop(1).map { worktree.relativize(Path.of(it)).toString() }.filterNot { it in unsaid }.joinToString("") { file ->
            "$file\n" +
                REPORTS.keys.joinToString("") { analyzer ->
                    "  $analyzer ${outcomes[analyzer] ?: "OK"} 1.0 ms \n" +
                        workerFound.getValue(analyzer)[file].orEmpty().joinToString("") { "    ${it.line}:${it.column} ${it.rule}: Text.\n" }
                }
        }
    }

    private fun gradle(names: List<String>): String {
        tasks += names
        if (names == listOf(Scratch.FORMAT_TASK)) {
            formatting += scratch.readText()
            scratch.writeText(gradleFormats)
            return GRADLE_PRINTED
        }
        for ((analyzer, files) in gradleFound.filterKeys { it !in unwritten }) {
            val report = report(analyzer).also { it.parent.createDirectories() }
            report.writeText(if (analyzer == "lint") lintXml(files) else detektXml(worktree, files))
        }
        return GRADLE_PRINTED
    }
}

private class Permitted(
    val worktree: Path,
    worker: List<Pair<String, Set<Finding>>>,
    task: List<Set<Finding>>,
) {
    val printed = mutableListOf<String>()
    val manifest: Path = worktree.resolve(Scratch.MANIFEST_FILE)
    val asked = mutableListOf<String>()
    private val said = worker.toMutableList()
    private val reported = task.toMutableList()
    val comparison = GradleComparison(Checks(printed::add), worktree, ::launch, ::gradle) { "" }

    init {
        manifest.parent.createDirectories()
        manifest.writeText("<manifest>\n</manifest>\n")
        worktree.resolve(Scratch.MANIFEST_RELATIVE).parent.createDirectories()
    }

    private fun launch(words: List<String>): String {
        asked += "${words.first()} with ${manifest.readText().lines().size - 1} manifest lines"
        val (outcome, findings) = said.removeFirst()
        return "${Scratch.MANIFEST_RELATIVE}\n  lint $outcome 1.0 ms \n" +
            findings.joinToString("") { "    ${it.line}:${it.column} ${it.rule}: Text.\n" }
    }

    private fun gradle(names: List<String>): String {
        asked += names.joinToString(" ")
        val report = worktree.resolve("app").resolve(REPORTS.getValue("lint")).also { it.parent.createDirectories() }
        report.writeText(lintXml(mapOf(Scratch.MANIFEST_RELATIVE to reported.removeFirst())))
        return GRADLE_PRINTED
    }
}

private val NO_PERMISSION = Finding("MissingPermission", 11, 9)
private val NOT_ASKED = Finding("NotificationPermission", 16, 9)
private val MANIFEST_HELD =
    listOf(
        "ok    lint reports MissingPermission and NotificationPermission in an application's file as Gradle's lintDebug does",
        "ok    once the manifest asks for the permission, lint does not report MissingPermission before a build merges it",
        "ok    and reports what Gradle's lintDebug does once one has",
    )

class AgainstGradleTest {
    @TempDir
    lateinit var temporary: Path

    private var directories = 0

    private fun permitted(
        worker: List<Pair<String, Set<Finding>>>,
        task: List<Set<Finding>> = listOf(setOf(NO_PERMISSION, NOT_ASKED), setOf(NOT_ASKED))
    ) =
        Permitted(temporary.toRealPath().resolve("permitted${directories++}").createDirectories(), worker, task)

    @Test
    fun `passes if the worker tracks manifest edits whether it answers or declines before the merge`() {
        val both = "OK" to setOf(NO_PERMISSION, NOT_ASKED)
        val declining = permitted(listOf(both, "DEGRADED" to emptySet(), "OK" to setOf(NOT_ASKED)))
        val answering = permitted(listOf(both, "OK" to setOf(NOT_ASKED), "OK" to setOf(NOT_ASKED)))

        listOf(declining, answering).forEach { it.comparison.manifest() }

        assertThat(declining.printed).containsExactlyElementsIn(MANIFEST_HELD).inOrder()
        assertThat(answering.printed).containsExactlyElementsIn(MANIFEST_HELD).inOrder()
        assertThat(declining.asked)
            .containsExactly(
                "check with 2 manifest lines",
                "lintDebug",
                "check with 3 manifest lines",
                "lintDebug",
                "check with 3 manifest lines",
            )
            .inOrder()
        assertThat(declining.manifest.readText()).isEqualTo("<manifest>\n${Scratch.PERMISSION}</manifest>\n")
    }

    @Test
    fun `fails if the worker uses a stale merge or fails to lint the module as an app`() {
        val both = "OK" to setOf(NO_PERMISSION, NOT_ASKED)
        val stale = permitted(listOf(both, both, "OK" to setOf(NOT_ASKED)))
        val library = permitted(listOf("OK" to setOf(NO_PERMISSION), "OK" to emptySet(), "OK" to emptySet()))

        listOf(stale, library).forEach { it.comparison.manifest() }

        assertThat(stale.printed.filter { it.startsWith("FAIL") }).containsExactly(MANIFEST_HELD[1].replace("ok  ", "FAIL"))
        assertThat(library.printed.filter { it.startsWith("FAIL") })
            .containsExactly(MANIFEST_HELD[0].replace("ok  ", "FAIL"), MANIFEST_HELD[2].replace("ok  ", "FAIL"))
            .inOrder()
        assertThat(library.printed).contains("        the worker: OK [$NO_PERMISSION], Gradle: [$NO_PERMISSION, $NOT_ASKED]")
    }

    private fun module(): Module =
        Module(temporary.toRealPath().resolve("against${directories++}").createDirectories())

    @Test
    fun `passes when worker findings match Gradle in every file`() {
        val module = module()

        module.comparison.analyzers()

        assertThat(module.printed).containsExactlyElementsIn(HELD).inOrder()
    }

    @Test
    fun `runs 3 Gradle tasks once and checks main, scratch, build script and XML resources in one request`() {
        val module = module()

        module.comparison.analyzers()

        assertThat(module.tasks).containsExactly(listOf("detekt", "detektDebug", "lintDebug"))
        assertThat(module.launched)
            .containsExactly(
                listOf("check") +
                    listOf(SCRATCH, Scratch.GIVEN_RELATIVE, Scratch.ORIGIN_RELATIVE, Scratch.REFERENCE_RELATIVE)
                        .plus(listOf(Scratch.SIBLINGS_RELATIVE, NEIGHBOR))
                        .plus(listOf(TEST_SCRATCH, Scratch.LATE_RELATIVE, Scratch.FIXTURE_RELATIVE, SCRIPT))
                        .plus(CHECKED_LAYOUTS)
                        .map { module.worktree.resolve(it).toString() }
            )
    }

    @Test
    fun `ignores stale reports when a task writes no new report`() {
        val module = module()
        module.report("detekt-tr").also { it.parent.createDirectories() }.writeText(detektXml(module.worktree, FOUND.getValue("detekt-tr")))
        module.unwritten = setOf("detekt-tr")

        module.comparison.analyzers()

        assertThat(module.printed)
            .containsExactly(
                HELD[0],
                "FAIL  Gradle's detektDebug wrote its report",
                "        FAILURE: Build failed with an exception.",
                "        3 tasks failed",
                HELD[2],
                HELD[3],
                HELD[5],
                HELD[6],
                HELD[7],
                HELD[8],
                "FAIL  and both report UnnecessarySafeCall in the scratch file",
                "        [false, true]",
                HELD[10],
                HELD[11],
                HELD[12],
                HELD[13],
                HELD[14],
                HELD[15],
                HELD[16],
                HELD[17],
                HELD[18],
                HELD[19],
                HELD[20],
                HELD[21],
                HELD[22],
                HELD[23],
                HELD[24],
                ORIGIN_FAILED,
                "        [[], [11]]",
            )
            .inOrder()
    }

    @Test
    fun `fails if the worker misclassifies a local function as external or reports neither call`() {
        val reporting = module()
        val silent = module()
        reporting.workerFound = FOUND.with("detekt-tr", Scratch.ORIGIN_RELATIVE, INSIDE, OUTSIDE)
        silent.workerFound = FOUND.with("detekt-tr", Scratch.ORIGIN_RELATIVE)

        listOf(reporting, silent).forEach { it.comparison.analyzers() }

        assertThat(reporting.failed()).containsExactly(TYPED_FAILED, ORIGIN_FAILED).inOrder()
        assertThat(reporting.printed).contains("        [[11], [8, 11]]")
        assertThat(silent.failed()).containsExactly(TYPED_FAILED, ORIGIN_FAILED).inOrder()
        assertThat(silent.printed).contains("        [[11], []]")
    }

    @Test
    fun `worker-only findings fail the analyzer and show both results for each differing file`() {
        val module = module()
        module.workerFound = FOUND.with("detekt", NEIGHBOR, MAGIC).with("detekt", SCRATCH, UNDOCUMENTED, MAGIC)

        module.comparison.analyzers()

        assertThat(module.failed()).containsExactly("FAIL  detekt reports what Gradle's detekt does in each of the module's 6 files")
        assertThat(module.printed.subList(4, 6))
            .containsExactly(
                "        $SCRATCH: the worker: OK [('MagicNumber', 9, 20), $UNDOCUMENTED], Gradle: [$UNDOCUMENTED]",
                "        $NEIGHBOR: the worker: OK [('MagicNumber', 9, 20)], Gradle: []",
            )
            .inOrder()
    }

    @Test
    fun `missing or misplaced worker findings fail the analyzer`() {
        val module = module()
        module.gradleFound = FOUND.with("detekt-tr", NEIGHBOR, MAGIC).with("lint", SCRATCH, NEW_API.copy(column = 39))

        module.comparison.analyzers()

        assertThat(module.failed())
            .containsExactly(
                "FAIL  detekt-tr reports what Gradle's detektDebug does in each of the module's 6 files",
                "FAIL  lint reports what Gradle's lintDebug does in each of the module's 6 files",
            )
            .inOrder()
        assertThat(module.printed).contains("        $NEIGHBOR: the worker: OK [], Gradle: [('MagicNumber', 9, 20)]")
        assertThat(module.printed).contains("        $SCRATCH: the worker: OK [('NewApi', 4, 38)], Gradle: [('NewApi', 4, 39)]")
    }

    @Test
    fun `a failed worker analyzer fails the check even if its findings match Gradle`() {
        val module = module()
        module.outcomes = mapOf("detekt" to "STALE")

        module.comparison.analyzers()

        assertThat(module.failed()).containsExactly("FAIL  detekt reports what Gradle's detekt does in each of the module's 6 files")
        assertThat(module.printed).contains("        $SCRATCH: the worker: STALE [$UNDOCUMENTED], Gradle: [$UNDOCUMENTED]")
        assertThat(module.printed).contains("        $NEIGHBOR: the worker: STALE [], Gradle: []")
    }

    @Test
    fun `an omitted file counts as missing for every analyzer`() {
        val module = module()
        module.unsaid = setOf(NEIGHBOR)

        module.comparison.analyzers()

        assertThat(module.failed())
            .containsExactly(
                "FAIL  detekt reports what Gradle's detekt does in each of the module's 6 files",
                "FAIL  detekt-tr reports what Gradle's detektDebug does in each of the module's 6 files",
                "FAIL  lint reports what Gradle's lintDebug does in each of the module's 6 files",
            )
            .inOrder()
        assertThat(module.printed.filter { it == "        $NEIGHBOR: the worker: missing [], Gradle: []" }).hasSize(3)
    }

    @Test
    fun `a lint mismatch in the build script fails only that script`() {
        val differing = listOf(module().also { it.workerFound = FOUND.with("lint", SCRIPT) }, module().also { it.unsaid = setOf(SCRIPT) })

        differing.forEach { it.comparison.analyzers() }

        assertThat(differing.flatMap { it.failed() }).containsExactly(SCRIPT_FAILED, SCRIPT_FAILED)
        assertThat(differing[0].printed).contains("        the worker: OK [], Gradle: [('GradleDependency', 12, 5)]")
        assertThat(differing[1].printed).contains("        the worker: missing [], Gradle: [('GradleDependency', 12, 5)]")
    }

    @Test
    fun `treats a missing build script lint report as an empty set of findings`() {
        val module = module()
        module.unwritten = setOf("lint")

        module.comparison.analyzers()

        assertThat(module.printed).contains(SCRIPT_FAILED)
        assertThat(module.printed).contains("        the worker: OK [('GradleDependency', 12, 5)], Gradle: []")
        assertThat(module.printed).doesNotContain(HELD[5])
    }

    @Test
    fun `fails if both the worker and Gradle miss the planted problem`() {
        val module = module()
        module.gradleFound = FOUND.with("detekt", SCRATCH).with("lint", TEST_SCRATCH)
        module.workerFound = module.gradleFound

        module.comparison.analyzers()

        assertThat(module.printed)
            .containsExactlyElementsIn(
                HELD.take(8) +
                    listOf("FAIL  and both report UndocumentedPublicClass in the scratch file", "        [false, false]", HELD[9], HELD[10]) +
                    listOf("FAIL  and both report NewApi in the scratch file among the tests", "        [false, false]") +
                    HELD.drop(12)
            )
            .inOrder()
    }

    @Test
    fun `shows Gradle first when only Gradle finds the planted problem`() {
        val module = module()
        module.workerFound = FOUND.with("lint", SCRATCH)

        module.comparison.analyzers()

        assertThat(module.printed.takeLast(17))
            .containsExactlyElementsIn(listOf("FAIL  and both report NewApi in the scratch file", "        [true, false]") + HELD.drop(11))
            .inOrder()
    }

    @Test
    fun `a Gradle-only finding on a same-file property reference fails both lint and reference checks`() {
        val module = module()
        module.workerFound = FOUND.with("lint", Scratch.REFERENCE_RELATIVE)

        module.comparison.analyzers()

        assertThat(module.failed())
            .containsExactly(
                "FAIL  lint reports what Gradle's lintDebug does in each of the module's 6 files",
                "FAIL  and both report ResourceType in the scratch file that refers to its own property",
            )
            .inOrder()
        assertThat(module.printed).contains("        ${Scratch.REFERENCE_RELATIVE}: the worker: OK [], Gradle: [$NO_STRING]")
    }

    @Test
    fun `a Gradle-only finding on a same-file base class fails both analyzer and inheritance checks`() {
        val module = module()
        module.workerFound = FOUND.with("lint", Scratch.SIBLINGS_RELATIVE)

        module.comparison.analyzers()

        assertThat(module.failed())
            .containsExactly(
                "FAIL  lint reports what Gradle's lintDebug does in each of the module's 6 files",
                "FAIL  and both report ValidFragment in the scratch file that extends a class of its own",
            )
            .inOrder()
        assertThat(module.printed).contains("        ${Scratch.SIBLINGS_RELATIVE}: the worker: OK [], Gradle: [$NO_FRAGMENT]")
    }

    @Test
    fun `a Gradle-only resource finding fails both analyzer and resource checks`() {
        val module = module()
        module.workerFound = FOUND.with("lint", Scratch.GIVEN_RELATIVE, NO_SUCH_KIND)

        module.comparison.analyzers()

        val sides = "the worker: OK [$NO_SUCH_KIND], Gradle: [$TOO_FEW, $NO_SUCH_KIND]"

        assertThat(module.failed())
            .containsExactly("FAIL  lint reports what Gradle's lintDebug does in each of the module's 6 files", GIVEN_FAILED)
            .inOrder()
        assertThat(module.printed).contains("        ${Scratch.GIVEN_RELATIVE}: $sides")
    }

    @Test
    fun `only the file with a worker-only finding in a test using module resources fails comparison`() {
        val module = module()
        module.workerFound = FOUND.with("lint", Scratch.LATE_RELATIVE, TOO_FEW, NO_SUCH_VIEW)

        module.comparison.analyzers()

        val sides = "the worker: OK [$NO_SUCH_VIEW, $TOO_FEW], Gradle: [$NO_SUCH_VIEW]"

        assertThat(module.failed()).containsExactly(LATE_FAILED)
        assertThat(module.printed).contains("        ${Scratch.LATE_RELATIVE}: $sides")
    }

    @Test
    fun `a worker-only finding in test fixtures fails only the test fixture check`() {
        val module = module()
        module.workerFound = FOUND.with("lint", Scratch.FIXTURE_RELATIVE, NO_STRING)

        module.comparison.analyzers()

        assertThat(module.failed()).containsExactly(FIXTURE_FAILED)
        assertThat(module.printed.dropLast(1).last()).isEqualTo("        ${Scratch.FIXTURE_RELATIVE}: the worker: OK [$NO_STRING], Gradle: []")
    }

    @Test
    fun `fails on resource lint mismatches and shows both results for each affected file`() {
        val module = module()
        module.workerFound = FOUND.with("lint", WIDE, HARDCODED).with("lint", ALONE)

        module.comparison.analyzers()

        assertThat(module.failed())
            .containsExactly(RESOURCES_FAILED, "FAIL  and both report MissingDefaultResource in layout-land/entangler_regression_alone.xml")
            .inOrder()
        assertThat(module.printed).contains("        $WIDE: the worker: OK [$HARDCODED], Gradle: []")
        assertThat(module.printed).contains("        $ALONE: the worker: OK [], Gradle: [$NO_DEFAULT]")
        assertThat(module.printed.dropLast(10).last()).isEqualTo("        [true, false]")
    }

    @Test
    fun `fails if both sides miss the same planted layout issue`() {
        val module = module()
        module.gradleFound = FOUND.with("lint", LAYOUT, UNDESCRIBED, HARDCODED)
        module.workerFound = module.gradleFound

        module.comparison.analyzers()

        assertThat(module.failed()).containsExactly("FAIL  and both report DuplicateIds in layout/entangler_regression.xml")
        assertThat(module.printed).contains(HELD[7])
    }

    @Test
    fun `passes when format and Gradle make the same changes to an unformatted file`() {
        val module = module()

        module.comparison.format()

        assertThat(module.printed).containsExactly(FORMAT_HELD)
        assertThat(module.launched).containsExactly(listOf("format", module.scratch.toString()))
        assertThat(module.tasks).containsExactly(listOf("spotlessApply"))
        assertThat(module.formatting).containsExactly(Scratch.UNFORMATTED)
    }

    @Test
    fun `shows Gradle output on failure when format and Gradle produce different files`() {
        val module = module()
        module.workerFormats = Scratch.CLEAN + "\n"

        module.comparison.format()

        assertThat(module.printed)
            .containsExactly(FORMAT_FAILED, "        FAILURE: Build failed with an exception.", "        3 tasks failed")
            .inOrder()
    }

    @Test
    fun `fails if both format and Gradle leave the unformatted file unchanged`() {
        val module = module()
        module.workerFormats = Scratch.UNFORMATTED
        module.gradleFormats = Scratch.UNFORMATTED

        module.comparison.format()

        assertThat(module.failed()).containsExactly(FORMAT_FAILED)
    }

    @Test
    fun `accepts an unchecked release variant but fails on a reported error when release is unbuilt`() {
        val unchecked = module()
        unchecked.workerTells =
            "$VARIANT\n  detekt-tr  OK        31.0 ms   not checked for release: the release classes of app are not built here\n"
        val telling = module()
        val stale = unchecked.worktree.resolve("app/build/intermediates/built_in_kotlinc/release/classes").createDirectories()

        unchecked.comparison.unbuilt()
        telling.comparison.unbuilt()

        assertThat(unchecked.printed).containsExactly(UNBUILT_HELD)
        assertThat(telling.printed.first()).isEqualTo(UNBUILT_HELD.replace("ok  ", "FAIL"))
        assertThat(stale.exists()).isFalse()
        assertThat(unchecked.worktree.resolve(VARIANT).exists()).isFalse()
        assertThat(unchecked.tasks).containsExactly(listOf("compileReleaseKotlin"))
    }

    @Test
    fun `passes when the worker reports the same release compilation errors as Gradle`() {
        val module = module()

        module.comparison.variant()

        assertThat(module.printed).containsExactly(VARIANT_HELD)
        assertThat(module.launched).containsExactly(listOf("check", module.worktree.resolve(VARIANT).toString()))
        assertThat(module.tasks).containsExactly(listOf("compileReleaseKotlin"))
    }

    @Test
    fun `fails and shows both results if the worker skips the other variant or disagrees on error location`() {
        val silent = module()
        silent.workerTells = "$VARIANT\n  detekt-tr  OK        31.0 ms   \n"
        val elsewhere = module()
        elsewhere.workerTells = TOLD.replace("8:26", "8:27")
        val compiling = module()
        compiling.gradleFails = ""

        listOf(silent, elsewhere, compiling).forEach { it.comparison.variant() }

        assertThat(silent.printed.take(2))
            .containsExactly(
                VARIANT_FAILED,
                "        the worker: [], Gradle: [3:25 Unresolved reference 'debugtools'., 8:26 Unresolved reference 'Probe'.]"
            )
            .inOrder()
        assertThat(elsewhere.printed.first()).isEqualTo(VARIANT_FAILED)
        assertThat(compiling.printed.first()).isEqualTo(VARIANT_FAILED)
    }

    @Test
    fun `checks a file using a newly added dependency and restores the build script`() {
        val module = module()

        module.comparison.edited()

        assertThat(module.printed).containsExactly(EDITED_HELD)
        assertThat(module.launched)
            .containsExactly(
                listOf("sync", module.worktree.toString()),
                listOf("check", module.worktree.resolve(Scratch.EDITED_RELATIVE).toString()),
            )
            .inOrder()
        assertThat(module.scripts).containsExactly(Scratch.ADDED)
        assertThat(module.worktree.resolve(SCRIPT).readText()).isEmpty()
        assertThat(module.worktree.resolve(Scratch.EDITED_RELATIVE).readText()).isEqualTo(Scratch.EDITED)
        assertThat(module.tasks).containsExactly(listOf("compileReleaseKotlin"), listOf("compileReleaseKotlin"))
    }

    @Test
    fun `fails and restores the script if the worker flags a dependency just added to all variants`() {
        val module = module()
        module.workerTells = TOLD + "    4:25 UNRESOLVED_REFERENCE: does not compile for release: Unresolved reference 'labels'.\n"

        module.comparison.edited()

        assertThat(module.printed.first()).isEqualTo(EDITED_FAILED)
        assertThat(module.worktree.resolve(SCRIPT).readText()).isEmpty()
    }

    @Test
    fun `returns Gradle stderr for the requested tasks`() {
        val worktree = wrapper(temporary, "echo printed\necho \"e: $@\" >&2\nexit 1")

        assertThat(gradleErrors(worktree, listOf("compileReleaseKotlin")))
            .isEqualTo("e: --continue --console=plain -q :app:compileReleaseKotlin\n")
    }

    @Test
    fun `runs module tasks quietly, continues after failures and returns Gradle output`() {
        val worktree = wrapper(temporary, "pwd -P\necho \"$@\"\necho errors >&2\nexit 1")

        val printed = gradle(worktree, listOf("detekt", "lintDebug"))

        assertThat(printed).isEqualTo("${worktree.toRealPath()}\n--continue --console=plain -q :app:detekt :app:lintDebug\n")
    }

    @Test
    fun `keeps only the end of Gradle output`() {
        val worktree = wrapper(temporary, "head -c 5000 /dev/zero | tr '\\0' x\necho end")

        assertThat(gradle(worktree, emptyList())).isEqualTo("x".repeat(3996) + "end\n")
    }
}
