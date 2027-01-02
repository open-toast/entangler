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
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.LintOptions
import com.toasttab.entangler.analyzer.api.ManifestFacts
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.REBUILDING
import com.toasttab.entangler.analyzer.api.SourceFacts
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.lint.LintAnalyzer
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val SOURCE = "app/src/main/kotlin/app/A.kt"
private const val CONTENT = "package app\n\nclass A\n"
private const val CHECKS = "rules/build/libs/checks.jar"
private const val BASE = "app/src/main/kotlin/app/Base.kt"
private const val BASE_CONTENT = "package app\n\nopen class Base\n"
private const val MISSING_CLASS = "Class referenced in the layout file, `%s`, was not found in the project or the libraries"
private const val BASELINE =
    """<?xml version="1.0" encoding="UTF-8"?>
<issues format="6" by="lint 8.13.0">
    <issue id="NewApi" message="in A">
        <location file="src/main/kotlin/app/A.kt" line="3"/>
    </issue>
    <issue id="NewApi" message="in B">
        <location file="src/main/kotlin/app/B.kt" line="3"/>
    </issue>
</issues>
"""

private fun project(
    lintJar: Path,
    path: String,
    dir: String,
    lint: String = "",
    compile: String = """"models": []""",
    script: String = "",
): String =
    """{"path": "$path", "dir": "$dir"$script, "compile": {$compile}, "sections": {"lint": {"agp": "9.5.1", "classpath": ["$lintJar"]$lint}}}"""

private class Linted(
    directory: Path,
    lintJar: Path,
    lint: String = "",
    compile: String = """"models": []""",
    rootProject: String = project(lintJar, ":", ""),
    script: String = ""
) {
    val engine = SyncedEngine(directory, rootProject, project(lintJar, ":app", "app", lint, compile, script))
    val root: Path = engine.synced.main
    var compiled: ModuleClasspath = compiledAgainst(root, "app", emptyList(), "first")
    val build = SteeredBuild(engine.host.build)
    val tools = ScriptedTools<LintSettings>(kept = 1)
    val host = SteeredHost(engine.host, build, tools)
    val analyzer = LintAnalyzer(host)

    fun plan(relPath: String): Plan =
        analyzer.plan(engine.target(relPath, CONTENT))

    fun skipped(relPath: String): String =
        (plan(relPath) as Plan.Skip).reason

    fun run(): Verdict {
        build.usual = compiled
        return (plan(SOURCE) as Plan.Run).body()
    }
}

private fun finding(rule: String, line: Int, severity: String, file: String = SOURCE): ToolFinding =
    ToolFinding(rule, "$rule at $line", file, line, 1, severity)

class LintVerdictTest(
    @param:TempDir private val temporary: Path
) {
    private val fetched: Path = temporary.resolve("fetched").createDirectories().toRealPath()
    private val lintJar = fetched.resolve("lint-gradle-32.5.1.jar").also { it.writeText("") }
    private val groovyJar = fetched.resolve("groovy-4.0.jar").also { it.writeText("") }

    @Test
    fun `skips lint and reports a rebuild if classes changed less than 2 s before listing`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val classes = lint.root.resolve("app/build/classes").createDirectories()
        compiledPackage(classes)
        val listed = Instant.now()
        val compiled = compiledAgainst(lint.root, "app", listOf(classes), "first")
        lint.build.usual = compiled.copy(classes = ClassListing.of(listOf(classes), listed))

        val plan = lint.plan(SOURCE) as Plan.Run
        val verdict = plan.body()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.unsettled).isTrue()
        assertThat(verdict.watch).isEqualTo(classes)
        assertThat(verdict.against).isEqualTo("$classes was changed less than two seconds before it was listed")
        assertThat(verdict.settles).isAtMost(listed.plusSeconds(2))
        assertThat(plan.session).isNull()
        assertThat(lint.tools.requests).isEmpty()
        assertThat(lint.build.rereads).hasSize(1)
    }

    @Test
    fun `refreshes a listing taken too soon after a class change and runs lint once classes settle`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val classes = lint.root.resolve("app/build/classes").createDirectories()
        compiledPackage(classes)
        val compiled = compiledAgainst(lint.root, "app", listOf(classes), "first")
        lint.build.usual = compiled.copy(classes = ClassListing.of(listOf(classes), Instant.now()))
        lint.build.reread = { lint.build.usual = compiled.copy(classes = ClassListing.of(listOf(classes), LONG_AFTER)) }
        lint.tools.reply = { told() }

        val verdict = (lint.plan(SOURCE) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(lint.tools.requests).hasSize(1)
        assertThat(lint.build.rereads).hasSize(1)
    }

    @Test
    fun `lint covers only Kotlin files, project scripts and resources in projects that run lint`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val bare = SyncedEngine(temporary.resolve("bare"), """{"path": ":", "dir": ""}""", """{"path": ":app", "dir": "app"}""")

        assertThat(lint.plan("app/README.md")).isEqualTo(Plan.NotApplicable)
        assertThat(lint.plan("app/gradle/build.gradle.kts")).isEqualTo(Plan.NotApplicable)
        assertThat(LintAnalyzer(bare.host).plan(bare.target(SOURCE, CONTENT))).isEqualTo(Plan.NotApplicable)
    }

    @Test
    fun `skips lint if no worktree built the check and names its build task if sync provided one`() {
        val unbuilt = Linted(temporary.resolve("unbuilt"), lintJar, """, "checks": ["$CHECKS"]""")
        val builders = project(lintJar, ":", "").replaceFirst("{", """{"builders": {"$CHECKS": ":rules:jar"}, """)
        val named =
            Linted(temporary.resolve("named"), lintJar, """, "checks": ["$CHECKS"]""", rootProject = builders).plan(SOURCE) as Plan.Skip

        assertThat(unbuilt.skipped(SOURCE)).isEqualTo("no worktree has built $CHECKS (the sync named no task that builds it)")
        assertThat(named.reason).isEqualTo("no worktree has built $CHECKS (:rules:jar builds it)")
        assertThat(named.tasks).containsExactly(":rules:jar")
    }

    @Test
    fun `requests a resync if sync recorded only a check declaration or a downloaded check jar is missing`() {
        val gone = fetched.resolve("gone-checks.jar")
        val declared = Linted(temporary.resolve("declared"), lintJar, """, "checks": ["project::rules"]""").plan(SOURCE) as Plan.Skip
        val missing = Linted(temporary.resolve("missing"), lintJar, """, "checks": ["$gone"]""").plan(SOURCE) as Plan.Skip

        assertThat(declared.reason).isEqualTo("the build was synced before a sync reported lint's check jars: sync again")
        assertThat(declared.sync).isTrue()
        assertThat(missing.reason).isEqualTo("$gone is gone, a jar of lint's checks: sync again")
        assertThat(missing.sync).isTrue()
    }

    @Test
    fun `passes lint a check from Gradle's cache alongside a locally built check`() {
        val kept = jarOf(fetched.resolve("fetched-checks.jar"), "a fetched check")
        val lint = Linted(temporary.resolve("lint"), lintJar, """, "checks": ["$CHECKS", "$kept"]""")
        lint.build.built = mapOf(CHECKS to jarOf(fetched.resolve("made-checks.jar"), "a check"))
        var project = ""
        lint.tools.reply = { request ->
            project = request.settings.args.let { Path.of(it[it.indexOf("--project") + 1]).readText() }
            told()
        }

        val verdict = lint.run()
        val given = Regex("<lint-checks jar=\"([^\"]+)\"").findAll(project).map { Path.of(it.groupValues[1]) }.toList()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(given).hasSize(2)
        assertThat(given.first().name).isEqualTo("${sha256(given.first().readBytes())}.jar")
        assertThat(given.last()).isEqualTo(kept)
    }

    @Test
    fun `lint uses a copy named by the check jar's hash and skips incomplete build outputs`() {
        val lint = Linted(temporary.resolve("lint"), lintJar, """, "checks": ["$CHECKS"]""")
        val jar = jarOf(fetched.resolve("built-checks.jar"), "a check")
        lint.build.built = mapOf(CHECKS to jar)
        var project = ""
        lint.tools.reply = { request ->
            project = request.settings.args.let { Path.of(it[it.indexOf("--project") + 1]).readText() }
            told()
        }

        val verdict = lint.run()
        val given = Path.of(project.substringAfter("<lint-checks jar=\"").substringBefore('"'))
        jar.writeBytes(jar.readBytes().let { it.copyOf(it.size / 2) })
        val skipped = lint.skipped(SOURCE)

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(given).isNotEqualTo(jar)
        assertThat(given.name).isEqualTo("${sha256(given.readBytes())}.jar")
        assertThat(skipped).isEqualTo("$CHECKS is not a whole jar, as while its build writes it: check the file again once it is built")
    }

    @Test
    fun `skips scripts and resources in the root project or modules with no lint model in any worktree`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)

        assertThat(lint.skipped("build.gradle.kts")).isEqualTo("the files of the root project are not ones lint is run on here")
        val unnamed = "no worktree has built a lint model for app (the sync named no task that writes one)"
        val writers = """"models": [], "writers": ["generateDebugLintModel"]"""
        val named = Linted(temporary.resolve("named"), lintJar, compile = writers).plan("app/build.gradle.kts") as Plan.Skip

        assertThat(lint.skipped("app/build.gradle.kts")).isEqualTo(unnamed)
        assertThat(lint.skipped("app/src/main/res/values/strings.xml")).isEqualTo(unnamed)
        assertThat(named.reason).isEqualTo("no worktree has built a lint model for app (:app:generateDebugLintModel writes it)")
        assertThat(named.tasks).containsExactly(":app:generateDebugLintModel")
    }

    @Test
    fun `skips Groovy scripts until sync identifies the build's Groovy runtime, then uses it`() {
        val unreported = Linted(temporary.resolve("unreported"), lintJar)
        val reported = Linted(temporary.resolve("reported"), lintJar, """, "groovy": ["$groovyJar"]""")
        reported.build.usual = reported.compiled

        assertThat(unreported.skipped("app/build.gradle"))
            .isEqualTo("which Groovy the build runs on is not known until the build is synced again")
        assertThat(reported.plan("app/build.gradle")).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `skips Kotlin files in source sets excluded by the build's lint options`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val ignoring =
            LintOptions(
                emptyList(),
                warningsAsErrors = false,
                checkTestSources = false,
                severities = emptyMap(),
                ignoreTestSources = true,
                ignoreTestFixtures = true,
            )
        val tests = lint.compiled.copy(lint = ignoring, facts = sourcesOfKind(SourceKind.UNIT_TESTS))
        val fixtures = lint.compiled.copy(lint = ignoring, facts = sourcesOfKind(SourceKind.TEST_FIXTURES))

        lint.build.usual = tests
        val unit = lint.plan(SOURCE)
        lint.build.usual = fixtures
        val fixture = lint.plan(SOURCE)
        lint.build.usual = lint.compiled.copy(lint = ignoring)
        val main = lint.plan(SOURCE)

        assertThat(unit).isEqualTo(Plan.NotApplicable)
        assertThat(fixture).isEqualTo(Plan.NotApplicable)
        assertThat(main).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `reports only lint errors on a line or on the whole target file, excluding run-wide errors`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.tools.reply = { request ->
            val file = request.path
            val found =
                listOf(
                    finding("NewApi", 3, "Error", file),
                    finding("StopShip", 2, "Fatal", file),
                    finding("UnusedResources", 3, "Warning", file),
                    finding("LintBaseline", 1, "Error", file),
                    finding("MissingTranslation", 0, "Error", file),
                    finding("Gathered", 0, "Error", ""),
                    finding("NewApi", 7, "Error", "${request.checkout}/app/src/main/kotlin/app/B.kt"),
                )
            told(found, "2 checks need the whole module")
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(
            verdict.findings.map {
                "${it.analyzer} ${it.rule} ${it.line}"
            }
        ).containsExactly("lint NewApi 3", "lint StopShip 2", "lint MissingTranslation 0").inOrder()
        assertThat(verdict.note).isEqualTo("2 checks need the whole module; the module's lint task checks them")
        assertThat(verdict.cold).isTrue()
    }

    @Test
    fun `prefers the variant's report task for unchecked issues, then the lint task covering the fewest extra variants`() {
        val lint =
            Linted(
                temporary.resolve("lint"),
                lintJar,
                """, "variants": {"lint": ["debug", "release"], "check": ["debug"], "lintDebug": ["Debug"], "verify": ["release"]}""",
            )
        lint.tools.reply =
            { ToolReply(ToolOutcome.TOLD, "lint could not check Planted", emptyList(), emptyList(), null, false, listOf("Planted")) }

        val debug = lint.run()
        lint.compiled = lint.compiled.copy(variant = "release", stamp = "second")
        val release = lint.run()

        assertThat(debug.outcome).isEqualTo(Outcome.OK)
        assertThat(debug.note).isEqualTo("lint could not check Planted; :app:lintDebug checks them")
        assertThat(debug.unchecked).isEqualTo(Unchecked("app", listOf("Planted"), ":app:lintDebug"))
        assertThat(release.note).isEqualTo("lint could not check Planted; :app:verify checks them")
        assertThat(release.unchecked).isEqualTo(Unchecked("app", listOf("Planted"), ":app:verify"))
    }

    @Test
    fun `reports once when lint cannot compare classpath classes with their sources`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val lib = "cannot tell whether the classes of lib are behind their sources, as nothing says when they were compiled"
        val plain = "cannot tell whether the classes of plain are behind their sources, as no sync read what they are compiled from"
        val behind = "findings that depend on classes that may be behind their sources"
        lint.compiled = lint.compiled.copy(unsure = listOf(lib, plain))
        lint.tools.reply = { told() }

        val alone = lint.run()
        lint.tools.reply =
            { ToolReply(ToolOutcome.TOLD, "lint could not check Planted", emptyList(), emptyList(), null, false, listOf("Planted")) }
        lint.compiled = lint.compiled.copy(stamp = "second")
        val both = lint.run()

        assertThat(alone.outcome).isEqualTo(Outcome.OK)
        assertThat(alone.note).isEqualTo("$lib; $plain")
        assertThat(alone.unchecked).isEqualTo(Unchecked("app", listOf(behind), null))
        assertThat(both.note).isEqualTo("$lib; $plain; lint could not check Planted; the module's lint task checks them")
        assertThat(both.unchecked).isEqualTo(Unchecked("app", listOf(behind, "Planted"), null))
    }

    @Test
    fun `lint skips class freshness warnings for build scripts because they resolve against no classes`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.compiled = lint.compiled.copy(unsure = listOf("cannot tell whether the classes of lib are behind their sources, as nothing says"))
        lint.build.usual = lint.compiled
        lint.tools.reply = { told() }

        val verdict = (lint.plan("app/build.gradle.kts") as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note).isNull()
        assertThat(verdict.unchecked).isNull()
    }

    @Test
    fun `passes lint the model used for the classpath if the variant matches plus jars synced since`() {
        val lint =
            Linted(
                temporary.resolve("lint"),
                lintJar,
                compile = """"models": [], "libraries": {"main": ["project::lib", "/fetched/added.jar"], "test": ["/fetched/added.jar"]}""",
            )
        val model = lint.compiled.origin.createDirectories()
        model.resolve("debug.xml").writeText("<variant/>\n")
        val given = mutableListOf<String?>()
        var synced = emptyList<String>()
        lint.tools.reply = { request ->
            given += request.settings.model
            synced = request.settings.synced
            told()
        }

        lint.run()
        lint.compiled = lint.compiled.copy(variant = "release", stamp = "second")
        lint.run()
        lint.compiled = lint.compiled.copy(variant = "debug", modeled = false, stamp = "third")
        lint.run()

        assertThat(given).containsExactly(model.toString(), null, null).inOrder()
        assertThat(synced).containsExactly("/fetched/added.jar")
    }

    @Test
    fun `fails with lint's reason when lint cannot run`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.tools.reply = { ToolReply(ToolOutcome.UNABLE, "lint could not read its project", emptyList(), emptyList(), null, false) }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("lint could not read its project")
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `retries if lint fails after a build rewrites or deletes a compile dependency`() {
        val failing = Linted(temporary.resolve("failing"), lintJar)
        failing.tools.reply = {
            failing.build.usual = failing.compiled.copy(stamp = "second")
            error("a class changed while it was read")
        }
        val jar = fetched.resolve("classes.jar").also { it.writeText("") }
        val missing = Linted(temporary.resolve("missing"), lintJar)
        missing.compiled = compiledAgainst(missing.root, "app", listOf(jar), "first")
        missing.tools.reply = { request ->
            jar.deleteExisting()
            told(listOf(ToolFinding("LintError", "$jar does not exist", request.path, 0, 0, "Error")))
        }
        val unable = Linted(temporary.resolve("unable"), lintJar)
        unable.tools.reply = {
            unable.build.usual = null
            ToolReply(ToolOutcome.UNABLE, "lint could not read its project", emptyList(), emptyList(), null, false)
        }

        val verdicts = listOf(failing.run(), missing.run(), unable.run())

        assertThat(verdicts.map { it.note }.distinct())
            .containsExactly("a build was rewriting the classes this file compiles against: check again once the build has ended")
        assertThat(verdicts.map { it.unsettled }.distinct()).containsExactly(true)
        assertThat(verdicts.flatMap { it.findings }).isEmpty()
    }

    @Test
    fun `reports lint findings even if a build rewrites the classpath during a successful run`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.tools.reply = { request ->
            lint.build.usual = lint.compiled.copy(stamp = "second")
            told(listOf(finding("NewApi", 3, "Error", request.path)))
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { it.rule }).containsExactly("NewApi")
    }

    @Test
    fun `rechecks after a class is deleted, rewritten or added during a successful run and reports lint findings on retry`() {
        val verdicts =
            RECOMPILES.mapIndexed { index, recompile ->
                val lint = Linted(temporary.resolve("lint$index"), lintJar)
                val classes = lint.root.resolve("app/build/classes")
                val nested = compiledPackage(classes)
                lint.compiled = compiledAgainst(lint.root, "app", listOf(classes), "first")
                lint.tools.reply = { request ->
                    recompile(nested)
                    told(listOf(finding("NewApi", 3, "Error", request.path)))
                }
                val during = lint.run()
                lint.compiled = compiledAgainst(lint.root, "app", listOf(classes), "first")
                lint.tools.reply = { request -> told(listOf(finding("NewApi", 3, "Error", request.path))) }
                during to lint.run()
            }

        assertThat(verdicts.map { (during, _) -> during.note }.distinct()).containsExactly(REBUILDING.note)
        assertThat(verdicts.map { (during, _) -> during.unsettled }.distinct()).containsExactly(true)
        assertThat(
            verdicts.map { (during, _) ->
                during.against?.substringAfterLast("/app/build/")
            }.distinct()
        ).containsExactly("classes changed")
        assertThat(verdicts.map { (_, after) -> after.outcome }.distinct()).containsExactly(Outcome.OK)
        assertThat(verdicts.flatMap { (_, after) -> after.findings.map { it.rule } }.distinct()).containsExactly("NewApi")
    }

    @Test
    fun `rechecks resources after a mid-run rebuild but reports lint findings for build scripts`() {
        val lint = Linted(temporary.resolve("lint"), lintJar, """, "groovy": ["$groovyJar"]""")
        val classes = lint.root.resolve("app/build/classes")
        val nested = compiledPackage(classes)
        lint.build.usual = compiledAgainst(lint.root, "app", listOf(classes), "first")
        val resource = lint.plan("app/src/main/res/values/strings.xml") as Plan.Run
        val script = lint.plan("app/build.gradle") as Plan.Run
        lint.tools.reply = {
            RECOMPILES[lint.tools.requests.size - 1](nested)
            told()
        }

        val told = resource.body()
        assertThat(told.note).isEqualTo(REBUILDING.note)
        assertThat(told.unsettled).isTrue()
        assertThat(told.against).isEqualTo("$classes changed")
        assertThat(script.body().outcome).isEqualTo(Outcome.OK)
    }

    @Test
    fun `requests a recheck if lint crashes after a build rewrites the classpath`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.tools.reply = {
            lint.build.usual = lint.compiled.copy(stamp = "second")
            throw AssertionError("a class was gone when it was read")
        }

        val verdict = lint.run()

        assertThat(verdict.note).isEqualTo(REBUILDING.note)
        assertThat(verdict.unsettled).isTrue()
    }

    @Test
    fun `reports the lint exception if the classpath stays unchanged`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.tools.reply = { throw AssertionError("lint gave up") }

        val failure = assertThrows<AssertionError> { lint.run() }

        assertThat(failure).hasMessageThat().isEqualTo("lint gave up")
    }

    @Test
    fun `requests a resync as replanning would if the tool fails after the module build script changes`() {
        val lint = Linted(temporary.resolve("lint"), lintJar, script = """, "script": "app/build.gradle"""")
        lint.tools.reply = {
            lint.root.resolve("app/build.gradle").writeText("// changed\n")
            error("a class is gone")
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.SKIPPED)
        assertThat(verdict.note)
            .isEqualTo("a build script changed since the build was synced: what app/src/main compiles against is known once it is synced again")
        assertThat(verdict.note).isEqualTo(lint.skipped(SOURCE))
        assertThat(verdict.sync).isTrue()
        assertThat(verdict.unsettled).isFalse()
    }

    @Test
    fun `reports the lint tool failure when compile dependencies stay unchanged`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.tools.reply = { error("lint broke") }

        val failure = assertThrows<IllegalStateException> { lint.run() }

        assertThat(failure).hasMessageThat().isEqualTo("lint broke")
    }

    @Test
    fun `fails with lint's own error and suppresses findings`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.tools.reply = { request ->
            val own = ToolFinding("LintError", "Unexpected failure during lint analysis", request.path, 0, 0, "Error")
            told(listOf(finding("NewApi", 3, "Error", request.path), own), reused = true)
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("Unexpected failure during lint analysis")
        assertThat(verdict.findings).isEmpty()
        assertThat(verdict.cold).isFalse()
    }

    @Test
    fun `when lint is unsure, degrades the run with lint's reason and suppresses findings`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.tools.reply = { request ->
            val found = listOf(finding("NewApi", 3, "Error", request.path))
            ToolReply(ToolOutcome.UNSURE, "the merged manifest may be out of date", found, emptyList(), null, true)
        }

        val verdict = lint.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note).isEqualTo("the merged manifest may be out of date")
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `deduplicates findings across variants and uses the first incomplete run's verdict`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        lint.build.asked = listOf(lint.compiled.copy(variant = "debug"), lint.compiled.copy(variant = "release", stamp = "second"))
        lint.build.usual = lint.compiled
        val body = (lint.plan(SOURCE) as Plan.Run).body
        lint.tools.reply = { request -> told(listOf(finding("NewApi", 3, "Error", request.path))) }

        val whole = body()
        lint.tools.reply = { request ->
            if (request.environment == lint.tools.requests[1].environment) {
                ToolReply(ToolOutcome.UNABLE, "lint could not read its project", emptyList(), emptyList(), null, false)
            } else {
                told(listOf(finding("NewApi", 3, "Error", request.path)))
            }
        }
        val broken = body()

        assertThat(whole.findings.map { it.rule }).containsExactly("NewApi")
        assertThat(lint.tools.requests.map { it.environment }.distinct()).hasSize(2)
        assertThat(broken.outcome).isEqualTo(Outcome.FAILED)
        assertThat(broken.note).isEqualTo("lint could not read its project")
    }

    @Test
    fun `passes the build's lint configuration from its tree and its lint options as arguments`() {
        val lint = Linted(temporary.resolve("lint"), lintJar, """, "config": "config/lint.xml"""")
        lint.root.resolve("config").createDirectories().resolve("lint.xml").writeText("<lint/>\n")
        val options =
            LintOptions(
                listOf("Typos"),
                warningsAsErrors = true,
                checkTestSources = false,
                severities = mapOf("StopShip" to "IGNORE", "NewApi" to "FATAL", "Range" to "WARNING"),
                ignoreTestSources = false,
                ignoreTestFixtures = false,
            )
        lint.build.usual = lint.compiled.copy(lint = options)
        var config: String? = null
        var args = emptyList<String>()
        lint.tools.reply = { request ->
            args = request.settings.args
            config = Path.of(args[args.indexOf("--config") + 1]).takeIf { it.endsWith("config/lint.xml") }?.readText()
            told()
        }

        val verdict = (lint.plan(SOURCE) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(config).isEqualTo("<lint/>\n")
        assertThat(args.joinToString(" ")).contains("--disable Typos,StopShip --fatal NewApi --warning Range -Werror")
    }

    @Test
    fun `passes lint the Android SDK, classpath, manifest, file baseline entries and test status`() {
        val lint = Linted(temporary.resolve("lint"), lintJar, """, "baseline": "app/lint-baseline.xml"""")
        lint.root.resolve("app/lint-baseline.xml").writeText(BASELINE)
        val sdk = fetched.resolve("sdk")
        val manifest = ManifestFacts("com.example.app", "26", "36", null, lint.root, emptyList())
        lint.build.usual =
            lint.compiled.copy(
                android = true,
                library = true,
                test = true,
                boot = listOf(sdk.resolve("platforms/android-36/android.jar")),
                compileTarget = "android-36",
                manifest = manifest,
            )
        var project = ""
        var given = ""
        var slice = ""
        lint.tools.reply = { request ->
            val args = request.settings.args
            project = Path.of(args[args.indexOf("--project") + 1]).readText()
            given = Path.of(project.substringAfter("<merged-manifest file=\"").substringBefore('"')).readText()
            slice = Path.of(args[args.indexOf("--baseline") + 1]).readText()
            told()
        }

        val verdict = (lint.plan(SOURCE) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(project).contains("<sdk dir=\"$sdk\"/>")
        assertThat(project).contains("<module name=\"app\" android=\"true\" library=\"true\" compute_source_roots=\"false\"")
        assertThat(project).contains(" compile-sdk-version=\"android-36\">\n<src file=")
        assertThat(project).containsMatch("<src file=\"[^\"]*/$SOURCE\" test=\"true\"/>")
        assertThat(project.substringAfter("<manifest file=\"").substringBefore('"')).endsWith("app/AndroidManifest.xml")
        assertThat(given).contains("package=\"com.example.app\"")
        assertThat(given).contains("android:minSdkVersion=\"26\"")
        assertThat(slice).contains("message=\"in A\"")
        assertThat(slice).doesNotContain("message=\"in B\"")
    }

    @Test
    fun `lint sees sibling resources and resolves classes declared in module sources`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val layout = "app/src/main/res/layout/screen.xml"
        listOf(layout, "app/src/main/res/values/ids.xml", "app/src/main/kotlin/com/example/Dial.kt").forEach {
            lint.root.resolve(it).apply { parent.createDirectories() }.writeText("<merge/>\n")
        }
        lint.build.usual = lint.compiled
        var project = ""
        var every = false
        lint.tools.reply = { request ->
            project = request.settings.args.let { Path.of(it[it.indexOf("--project") + 1]).readText() }
            every = request.settings.everyResource
            told(
                listOf(
                    ToolFinding("MissingClass", MISSING_CLASS.format("com.example.Dial"), request.path, 2, 5, "Error"),
                    ToolFinding("MissingClass", MISSING_CLASS.format("com.example.Gone"), request.path, 3, 5, "Error"),
                )
            )
        }

        val verdict = (lint.plan(layout) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { it.message }).containsExactly(MISSING_CLASS.format("com.example.Gone"))
        assertThat(Regex("<resource file=\"[^\"]*/(app/[^\"]*)\"/>").findAll(project).map { it.groupValues[1] }.toList())
            .containsExactly(layout, "app/src/main/res/values/ids.xml")
            .inOrder()
        assertThat(project).doesNotContain("<src file=")
        assertThat(every).isTrue()
    }

    @Test
    fun `keeps lint's failure reason for a resource even if a build rewrites the module's classes mid-run`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val layout = "app/src/main/res/layout/screen.xml"
        lint.root.resolve(layout).apply { parent.createDirectories() }.writeText("<merge/>\n")
        lint.build.usual = lint.compiled
        lint.tools.reply = {
            lint.build.usual = lint.compiled.copy(stamp = "second")
            ToolReply(ToolOutcome.UNABLE, "lint could not read its project", emptyList(), emptyList(), null, false)
        }

        val verdict = (lint.plan(layout) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo("lint could not read its project")
        assertThat(verdict.unsettled).isFalse()
    }

    @Test
    fun `lint gets referenced module files and a fingerprint of XML resources with the Kotlin file`() {
        fun given(directory: Path, strings: String): LintSettings {
            val lint = Linted(directory, lintJar)
            val resources = lint.root.resolve("app/src/main/res")
            resources.resolve("values/strings.xml").apply { parent.createDirectories() }.writeText(strings)
            lint.root.resolve(BASE).apply { parent.createDirectories() }.writeText(BASE_CONTENT)
            val facts = SourceFacts(SourceKind.MAIN, listOf(resources), emptyList(), null, emptyList(), TestFolders.NONE, emptyList())
            lint.build.usual = lint.compiled.copy(facts = facts)
            val verdict = (lint.analyzer.plan(lint.engine.target(SOURCE, "package app\n\nclass A : Base()\n")) as Plan.Run).body()
            assertThat(verdict.outcome).isEqualTo(Outcome.OK)
            return lint.tools.requests.single().settings
        }

        val empty = given(temporary.resolve("empty"), "<resources/>\n")
        val titled = given(temporary.resolve("titled"), "<resources><string name=\"title\">Title</string></resources>\n")

        assertThat(empty.beside.map { it.path.substringAfter("/repo/") to it.content }).containsExactly(BASE to BASE_CONTENT)
        assertThat(empty.resources.single()).endsWith("app/src/main/res")
        assertThat(empty.resourcesStamp).isNotEmpty()
        assertThat(titled.resourcesStamp).isNotEqualTo(empty.resourcesStamp)
    }

    @Test
    fun `reports outrun if a referenced file in the module changes after lint planning and replans the edit`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val base = lint.root.resolve(BASE).apply { parent.createDirectories() }
        base.writeText(BASE_CONTENT)
        lint.build.usual = lint.compiled
        val content = "package app\n\nclass A : Base()\n"
        val planned = lint.analyzer.plan(lint.engine.target(SOURCE, content)) as Plan.Run
        base.writeText("package app\n\nabstract class Base\n")

        val verdict = planned.body()
        val asked = lint.tools.requests.size
        val next = lint.analyzer.plan(lint.engine.target(SOURCE, content)) as Plan.Run
        val after = next.body()

        assertThat(listOf(verdict.outcome, verdict.outrun, verdict.unsettled)).containsExactly(Outcome.FAILED, true, true).inOrder()
        assertThat(verdict.note).isEqualTo("$BASE, which the file is read beside, was written while the file waited to be analyzed")
        assertThat(asked).isEqualTo(0)
        assertThat(next.fingerprint).isNotEqualTo(planned.fingerprint)
        assertThat(after.outcome).isEqualTo(Outcome.OK)
        assertThat(lint.tools.requests.single().settings.beside.single().content).isEqualTo("package app\n\nabstract class Base\n")
    }

    @Test
    fun `passes lint the Kotlin file and all 30 module files it references`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)
        val main = lint.root.resolve("app/src/main/kotlin/app").createDirectories()
        repeat(30) { main.resolve("Helper$it.kt").writeText("package app\n\nfun helper$it() = $it\n") }
        val content = "package app\n\nfun checks() {\n${(0 until 30).joinToString("") { "    helper$it()\n" }}}\n"
        lint.build.usual = lint.compiled

        val verdict = (lint.analyzer.plan(lint.engine.target(SOURCE, content)) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(lint.tools.requests.single().settings.beside.map { it.path.substringAfter("/app/src/main/kotlin/app/") })
            .containsExactlyElementsIn(List(30) { "Helper$it.kt" })
    }

    @Test
    fun `the analyzer trims and releases compiler sessions and trees cached by lint`() {
        val lint = Linted(temporary.resolve("lint"), lintJar)

        val before = lint.analyzer.release(listOf("unused"))
        lint.run()
        lint.analyzer.trim(Duration.ofMinutes(5))
        val closed = lint.analyzer.release(listOf("one", "two"))

        assertThat(before).isEqualTo(0)
        assertThat(lint.tools.trimmed).containsExactly(Duration.ofMinutes(5))
        assertThat(lint.host.trims).isEqualTo(1)
        assertThat(closed).isEqualTo(1)
        assertThat(lint.tools.released).containsExactly(listOf("one", "two"))
        assertThat(lint.host.released).containsExactly("unused", "one", "two").inOrder()
        assertThat(lint.analyzer.kept()).isEqualTo("1 sessions")
    }
}
