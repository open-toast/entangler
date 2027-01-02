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
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Built
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.Held
import com.toasttab.entangler.analyzer.api.MAX_SOURCES_BESIDE
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.ResourceClass
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.tool.CompileError
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.detekt.DetektAnalyzer
import com.toasttab.entangler.analyzer.detekt.TASK_SOURCES
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.cli.Compiled
import com.toasttab.entangler.engine.Holders
import com.toasttab.entangler.engine.REREAD
import com.toasttab.entangler.engine.ResultCache
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.SessionHistory
import com.toasttab.entangler.engine.WALKED
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle"}"""
private const val SOURCE = "app/src/main/kotlin/app/A.kt"
private const val CONTENT = "package app\n\nfun two(): Int = lib.Api.two()\n"
private const val REBUILDING = "a build was rewriting the classes this file compiles against: check again once the build has ended"
private const val FIXTURES_TASK = ":app:compileDebugTestFixturesKotlin"

private const val TYPED_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle",
        "compile": {"models": [], "apart": {"from": "debug", "main": {"release": {"lacks": [], "has": []}}}},
        "compiles": ["compileDebugKotlin", "compileReleaseKotlin"],
        "sources": {"compileDebugKotlin": ["app/src/main/kotlin"], "compileReleaseKotlin": ["app/src/main/kotlin"]},
        "classpaths": {"compileDebugKotlin": [], "compileReleaseKotlin": []},
        "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["%s"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "compile": "compileDebugKotlin", "sources": [{"path": "app/src/main/kotlin"}]}
        ]}}}"""

private val JAVA_APP =
    TYPED_APP.replace(
        """"sources": {""",
        """"outputs": {"compileDebugTestFixturesJavaWithJavac": "app/build/fixtures/java"},
        "sources": {"compileDebugTestFixturesKotlin": ["app/src/testFixtures/java"], """
    )

private const val UNTASKED_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle",
        "compile": {"models": [], "apart": {"from": "debug", "main": {"release": {"lacks": [], "has": []}}}},
        "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["%s"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "unknown": "the sync ran online", "sources": [{"path": "app/src/main/kotlin"}]}
        ]}}}"""

private const val TASKED_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle",
        "compile": {"models": [], "apart": {"from": "debug", "main": {"preview": {"lacks": [], "has": []}, "release": {"lacks": [], "has": []}}}},
        "compiles": ["compileDebugKotlin", "compilePreviewKotlin", "compileReleaseKotlin"],
        "sources": {"compileDebugKotlin": ["app/src/main/kotlin"], "compilePreviewKotlin": ["app/src/main/kotlin"],
            "compileReleaseKotlin": ["app/src/main/kotlin"]},
        "classpaths": {"compileDebugKotlin": ["%2${'$'}s"], "compilePreviewKotlin": ["app/build/preview/R.jar"], "compileReleaseKotlin": []},
        "outputs": {"compileReleaseKotlin": "app/build/out/release"},
        "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["%1${'$'}s"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "compile": "compileDebugKotlin", "sources": [{"path": "app/src/main/kotlin"}]}
        ]}}}"""

private const val SUITE_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle",
        "compile": {"models": []},
        "compiles": ["compileDebugKotlin", "compileDebugScreenTestKotlin"],
        "sources": {"compileDebugKotlin": ["app/src/main/kotlin"], "compileDebugScreenTestKotlin": ["app/src/screenTest/kotlin"]},
        "classpaths": {"compileDebugKotlin": [], "compileDebugScreenTestKotlin": []},
        "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["%s"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "compile": "compileDebugKotlin", "sources": [{"path": "app/src/main/kotlin"}]},
            {"name": "detektScreenTest", "typed": true, "checked": true, "compile": "compileDebugScreenTestKotlin",
                "sources": [{"path": "app/src/screenTest/kotlin"}]}
        ]}}}"""

private const val JAR = "app/build/merged/classes.jar"
private const val UNBUILT_JAR =
    "not built here: $JAR, which app/src/main compiles against (:app:compileDebugKotlin builds what it compiles against)"
private const val JARRED_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle",
        "compiles": ["compileDebugKotlin"],
        "sources": {"compileDebugKotlin": ["app/src/main/kotlin"]},
        "classpaths": {"compileDebugKotlin": ["$JAR"]},
        "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["%s"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "compile": "compileDebugKotlin", "sources": [{"path": "app/src/main/kotlin"}]}
        ]}}}"""

private val FLAVORED = listOf("HarborAudit", "HarborDebug", "HarborRelease", "MeadowAudit", "MeadowDebug", "MeadowRelease")

private fun flavored(cli: Path, checked: List<String>): String {
    val tasks = { named: (String) -> String -> FLAVORED.joinToString(", ", transform = named) }
    val detekt = { variant: String ->
        """{"name": "detekt$variant", "typed": true, "checked": ${variant in checked}, "compile": "compile${variant}Kotlin",
            "sources": [{"path": "app/src/main/kotlin"}]}"""
    }
    return """{"path": ":app", "dir": "app", "script": "app/build.gradle",
        "compiles": [${tasks { "\"compile${it}Kotlin\"" }}],
        "sources": {${tasks { "\"compile${it}Kotlin\": [\"app/src/main/kotlin\"]" }}},
        "classpaths": {${tasks { "\"compile${it}Kotlin\": [\"${resourceClass(it)}\"]" }}},
        "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["$cli"], "tasks": [
            {"name": "detekt", "checked": true, "sources": [{"path": "app/src/main/kotlin"}]}, ${tasks(detekt)}
        ]}}}"""
}

private fun resourceClass(variant: String): String =
    "app/build/r/${variant.replaceFirstChar { it.lowercase() }}/R.jar"

private const val COMPILING =
    """"baseline": "app/detekt-baseline.xml", "compiler": {"languageVersion": "2.3", "apiVersion": "2.2", "arguments": ["-Xcontext-parameters"],
        "optIn": ["kotlin.RequiresOptIn"], "explicitApi": "strict", "plugins": ["%s"], "pluginOptions": ["plugin:parcelize:out=<checkout>/app/build"]}, """
private const val BASELINE =
    """<?xml version="1.0" ?>
<SmellBaseline>
<ManuallySuppressedIssues></ManuallySuppressedIssues>
<CurrentIssues>
<ID>MagicNumber:A.kt:${'$'}7</ID>
<ID>MagicNumber:B.kt:${'$'}9</ID>
</CurrentIssues>
</SmellBaseline>
"""

private const val COMPILED = 1_700_000_000_000L
private const val RERUN =
    "A task Gradle finds up to date writes nothing: they were then compiled from what the file holds now, " +
        "and running the task with --rerun, which Gradle 7.6 and later have, writes them again."
private const val SET_FILES = 40
private const val OUTRUN = MAX_SOURCES_BESIDE + 6
private const val OUTRUN_IN = "lib/src/main/kotlin/lib"
private const val LARGE_SET = 300
private const val ENDED = 4
private const val CHANGED = "lib/src/main/kotlin/lib/Api.kt"
private const val USING = "package app\n\nimport lib.Api\n\nfun two(): Int = Api.two()\n"
private const val ORDERS = "app/src/testFixtures/kotlin/app/Orders.kt"
private const val ORDERING =
    "package app\n\nclass OrderPage {\n    fun seeTotal() = Unit\n}\n\nfun order(checks: OrderPage.() -> Unit) = OrderPage().checks()\n"
private const val ORDERED = "package app\n\nfun checks() {\n    order {\n        seeTotal()\n    }\n}\n"
private const val BEHIND_FIXTURES =
    "not analyzed yet: the debug test fixtures of app are behind $ORDERS, which declares order ($FIXTURES_TASK compiles them). " +
        "Read as source, $ORDERS did not give the compiler order. Check again once they are compiled."

private val UNINFERRED = CompileError(4, 5, "Cannot infer type for type parameter 'R'. Specify it explicitly.", "CANNOT_INFER_PARAMETER_TYPE")
private val ORDER = CompileError(4, 5, "Unresolved reference 'order'.", "UNRESOLVED_REFERENCE")
private val TOTAL = CompileError(5, 9, "Unresolved reference 'seeTotal'.", "UNRESOLVED_REFERENCE")
private val UNRESOLVED = CompileError(3, 18, "Unresolved reference 'Api'.", "UNRESOLVED_REFERENCE")
private const val UNLOADED =
    "the compiler plugin app.broken was not loaded (java.lang.NoSuchMethodError), and the compiler errors it would add or remove are not known"
private const val UNLOADED_ERRORS = "compiler errors of the compiler plugin app.broken"
private val MISMATCH = CompileError(5, 1, "Return type mismatch:\n    expected 'Int'.", "RETURN_TYPE_MISMATCH")

private const val FIXTURES_JAR = "app/build/fixtures/classes.jar"
private const val FIXTURES_SOURCES = "app/src/testFixtures/kotlin"
private const val FIXTURED_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle",
        "compile": {"models": [], "resources": {"app/build/R.jar": {"task": "generateDebugRFile", "variant": "debug"}}},
        "compiles": ["compileDebugKotlin", "compileDebugTestFixturesKotlin"],
        "generates": [%4${'$'}s],
        "friends": {"compileDebugKotlin": ["$FIXTURES_JAR"], "compileDebugTestFixturesKotlin": []},
        "sources": {"compileDebugKotlin": ["app/src/main/kotlin"], "compileDebugTestFixturesKotlin": ["$FIXTURES_SOURCES"]},
        "classpaths": {"compileDebugKotlin": [], "compileDebugTestFixturesKotlin": [%2${'$'}s]},
        "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["%1${'$'}s"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "compile": "compileDebugKotlin", "compiler": {},
                "sources": [{"path": "app/src/main/kotlin"}]},
            {"name": "detektFixtures", "typed": true, "checked": true, "compile": "compileDebugTestFixturesKotlin", "compiler": {%3${'$'}s},
                "sources": [{"path": "$FIXTURES_SOURCES"}]}
        ]}}}"""
private const val ORDERS_CLASSES = "app/OrderPage, app/OrdersKt, app/order, app/seeTotal"
private const val HELD_FOR_FIXTURES =
    "not analyzed yet: the debug test fixtures of app are behind $ORDERS, in $FIXTURES_JAR (:app:jarFixtures writes it). " +
        "Read as source, $ORDERS gives the file 2 compiler errors that it does not have against those classes, " +
        "first at 5:1 Return type mismatch: expected 'Int'. Check again once they are compiled."
private const val ERRORS_BESIDE = "2 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.; 9:18 Unresolved reference 'Api'."

private fun fixtured(directory: Path, cli: Path, against: String = "", compiler: String = "", generates: String = ""): TypedDetekt =
    TypedDetekt(directory, FIXTURED_APP.format(cli, against, compiler, generates))

private fun ModuleClasspath.release(entries: List<Path>): ModuleClasspath =
    of("release", entries, ClassListing.of(entries, LONG_AFTER)).copy(task = "compileReleaseKotlin", inputs = sources)

private fun apart(findings: List<ToolFinding>): ToolReply =
    ToolReply(ToolOutcome.TOLD, null, findings, emptyList(), null, true, emptyList(), null, listOf(UNRESOLVED.copy(line = 9), MISMATCH))

private fun erring(vararg errors: CompileError): ToolReply =
    ToolReply(ToolOutcome.TOLD, null, emptyList(), errors.toList(), null, true)

private class TypedDetekt(
    directory: Path,
    app: String,
) {
    val engine = SyncedEngine(directory, ROOT_PROJECT, app)
    val root: Path = engine.synced.main
    val classes: Path = root.resolve("app/build/classes").createDirectories()
    var compiled: ModuleClasspath =
        compiledAgainst(
            root,
            "app",
            listOf(classes),
            "first"
        ).copy(compiled = Long.MAX_VALUE, task = "compileDebugKotlin")
        private set
    val build = SteeredBuild(engine.host.build).also { it.usual = compiled }
    val tools = ScriptedTools<DetektSettings>(kept = 2)
    val analyzer = DetektAnalyzer(true, SteeredHost(engine.host, build, tools), tools)

    constructor(directory: Path, cli: Path) : this(directory, TYPED_APP.format(cli))

    fun onlyForDebug() {
        classes.resolve("lib").createDirectories().resolve("Api.class").writeText("")
        read()
        build.variants = mapOf("release" to compiled.release(emptyList()))
    }

    fun read() {
        compiled = compiledAgainst(root, "app", listOf(classes), "first").copy(compiled = Long.MAX_VALUE, task = "compileDebugKotlin")
        build.usual = compiled
    }

    val lib = Unbuilt("lib", "classes", listOf(root.resolve("lib/src/main/kotlin")), ":lib:compileKotlin", "")

    fun used(): String {
        val changed = "lib/src/main/kotlin/lib/Changed.kt"
        root.resolve(changed).also { it.parent.createDirectories() }.writeText("package lib\n")
        val strings = root.resolve("lib/src/main/res/values").createDirectories().resolve("strings.xml")
        strings.writeText("<resources/>")
        Files.setLastModifiedTime(strings, FileTime.fromMillis(Files.getLastModifiedTime(root.resolve(changed)).toMillis() + 1_000))
        return changed
    }

    fun still() {
        engine.ahead = Duration.ofMinutes(5)
    }

    fun changed(): Unbuilt {
        root.resolve(CHANGED).also { it.parent.createDirectories() }.writeText("package lib\n\nobject Api {\n    fun two(): Long = 2\n}\n")
        return Unbuilt("lib", "classes", listOf(root.resolve("lib/src/main/kotlin")), ":lib:compileKotlin", "")
    }

    fun outrun(count: Int): Unbuilt {
        val sources = root.resolve("lib/src/main/kotlin")
        val directory = sources.resolve("lib").createDirectories()
        repeat(count) { number ->
            val file = directory.resolve("Api$number.kt")
            file.writeText("package lib\n\nobject Api$number {\n    fun two(): Long = 2\n}\n")
            Files.setLastModifiedTime(file, FileTime.fromMillis(COMPILED + (number + 1) * 60_000L))
        }
        val lib = Unbuilt("lib", "classes", listOf(sources), ":lib:compileKotlin", "")
        build.usual = compiled.copy(uses = listOf("lib"), built = listOf(Built(lib, COMPILED, root)))
        return lib
    }

    fun run(content: String = CONTENT): Verdict =
        (analyzer.plan(engine.target(SOURCE, content)) as Plan.Run).body()

    fun changedFixtures(friend: Boolean = true): Unbuilt {
        val sources = root.resolve(FIXTURES_SOURCES)
        root.resolve(ORDERS).also { it.parent.createDirectories() }.writeText(ORDERING)
        val jar = root.resolve(FIXTURES_JAR).also { it.parent.createDirectories() }
        jar.writeText("")
        val set = Unbuilt("app", "debug test fixtures", listOf(sources), FIXTURES_TASK, "")
        val built = Built(set, COMPILED, root, listOf(sources), held = listOf(Held(jar, COMPILED, ":app:jarFixtures")))
        build.usual =
            compiled.copy(entries = compiled.entries + listOf(jar), friends = listOfNotNull(jar.takeIf { friend }), built = listOf(built))
        return set
    }

    fun unchangedFixture(relPath: String, content: String) {
        val file = root.resolve(relPath).also { it.parent.createDirectories() }
        file.writeText(content)
        Files.setLastModifiedTime(file, FileTime.fromMillis(COMPILED - 60_000))
    }

    fun fixtures(compiled: Long = COMPILED): Unbuilt {
        val sources = root.resolve("app/src/testFixtures/kotlin")
        root.resolve(ORDERS).also { it.parent.createDirectories() }.writeText(ORDERING)
        val set = Unbuilt("app", "debug test fixtures", listOf(sources), FIXTURES_TASK, "")
        val main = Unbuilt("app", "debug classes", listOf(root.resolve("app/src/main/kotlin")), ":app:compileDebugKotlin", "", true)
        build.usual = this.compiled.copy(built = listOf(Built(set, compiled, root)), generates = main)
        return set
    }
}

class DetektVerdictTest(
    @param:TempDir private val temporary: Path
) {
    private val fetched: Path = temporary.resolve("fetched").createDirectories().toRealPath()
    private val cli = fetched.resolve("detekt-cli-2.0.0.jar").also { it.writeText("") }

    @Test
    fun `skips analysis and reports a rebuild if classes changed less than 2 s before listing`() {
        val began = Instant.now()
        val detekt = TypedDetekt(temporary, cli)
        compiledPackage(detekt.classes)
        val listed = Instant.now()
        detekt.build.usual = detekt.compiled.copy(classes = ClassListing.of(listOf(detekt.classes), listed))

        val plan = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT)) as Plan.Run
        val verdict = plan.body()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
        assertThat(verdict.watch).isEqualTo(detekt.classes)
        assertThat(verdict.against).isEqualTo("${detekt.classes} was changed less than two seconds before it was listed")
        assertThat(verdict.settles).isGreaterThan(began.plusSeconds(1))
        assertThat(verdict.settles).isAtMost(listed.plusSeconds(2))
        assertThat(plan.session).isNull()
        assertThat(detekt.tools.requests).isEmpty()
        assertThat(detekt.build.rereads).containsExactly("compileDebugKotlin")
    }

    @Test
    fun `refreshes a listing taken too soon after a class change and analyzes once classes settle`() {
        val detekt = TypedDetekt(temporary, cli)
        compiledPackage(detekt.classes)
        val settled = detekt.compiled.copy(classes = ClassListing.of(listOf(detekt.classes), LONG_AFTER))
        detekt.build.usual = detekt.compiled.copy(classes = ClassListing.of(listOf(detekt.classes), Instant.now()))
        detekt.build.reread = { detekt.build.usual = settled }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests).hasSize(1)
        assertThat(detekt.build.rereads).containsExactly("compileDebugKotlin")
    }

    @Test
    fun `refreshes a listing taken too soon after a class change before compiling another variant`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val other = detekt.root.resolve("app/build/release").createDirectories()
        val release = { listed: Instant ->
            detekt.compiled
                .of("release", listOf(other), ClassListing.of(listOf(other), listed))
                .copy(task = "compileReleaseKotlin", inputs = detekt.compiled.sources)
        }
        detekt.build.variants = mapOf("release" to release(Instant.now()))
        detekt.build.reread = { detekt.build.variants = mapOf("release" to release(LONG_AFTER)) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false, true).inOrder()
        assertThat(detekt.build.rereads).containsExactly("compileReleaseKotlin")
    }

    @Test
    fun `skips analysis if even another variant's classes changed less than 2 s before listing`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val other = detekt.root.resolve("app/build/release").createDirectories()
        val release = detekt.compiled.of("release", listOf(other), ClassListing.of(listOf(other), Instant.now()))
        detekt.build.variants = mapOf("release" to release.copy(task = "compileReleaseKotlin", inputs = detekt.compiled.sources))

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.watch).isEqualTo(other)
        assertThat(verdict.settles).isNotNull()
        assertThat(detekt.tools.requests).isEmpty()
        assertThat(detekt.build.rereads).containsExactly("compileReleaseKotlin")
    }

    @Test
    fun `suggests rechecking after the build finishes if the tool fails after a classpath rewrite`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = {
            detekt.build.usual = detekt.compiled.copy(stamp = "second")
            error("a class changed while it was read")
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
        assertThat(verdict.findings).isEmpty()
        assertThat(verdict.against)
            .isEqualTo(
                "the classpath was read again and is another, and the run failed: java.lang.IllegalStateException: a class changed while it was read"
            )
    }

    @Test
    fun `suggests rechecking if the tool fails after a build deletes classes on the classpath`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = {
            detekt.classes.deleteExisting()
            error("a class is gone")
        }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
        assertThat(verdict.against).isEqualTo("${detekt.classes} is gone, and the run failed: java.lang.IllegalStateException: a class is gone")
    }

    @Test
    fun `requests a resync as replanning would if the tool fails after the module build script changes`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = {
            detekt.root.resolve("app/build.gradle").writeText("// changed\n")
            error("a class is gone")
        }

        val verdict = detekt.run()
        val planned = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT)) as Plan.Skip

        assertThat(verdict.outcome).isEqualTo(Outcome.SKIPPED)
        assertThat(verdict.note)
            .isEqualTo("a build script changed since the build was synced: what app/src/main compiles against is known once it is synced again")
        assertThat(verdict.note).isEqualTo(planned.reason)
        assertThat(verdict.sync).isTrue()
        assertThat(verdict.unsettled).isFalse()
    }

    @Test
    fun `suggests rechecking if the tool fails after the lint model disappears`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = {
            detekt.build.usual = null
            error("the model is gone")
        }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo(REBUILDING)
    }

    @Test
    fun `requests a recheck if a build deletes, rewrites or adds a class during a successful detekt run`() {
        val verdicts =
            RECOMPILES.mapIndexed { index, recompile ->
                val detekt = TypedDetekt(temporary.resolve("detekt$index"), cli)
                val nested = compiledPackage(detekt.classes)
                detekt.read()
                detekt.tools.reply = {
                    recompile(nested)
                    told(listOf(ToolFinding("MagicNumber", "This is a magic number.", SOURCE, 3, 18, "Error")))
                }
                detekt.run()
            }

        assertThat(verdicts.map { it.note }.distinct()).containsExactly(REBUILDING)
        assertThat(verdicts.map { it.unsettled }.distinct()).containsExactly(true)
        assertThat(verdicts.flatMap { it.findings }).isEmpty()
        assertThat(verdicts.map { it.against?.substringAfterLast(' ') }.distinct()).containsExactly("changed")
        assertThat(verdicts.map { it.against?.substringBeforeLast(' ')?.substringAfterLast('/') }.distinct()).containsExactly("classes")
    }

    @Test
    fun `requests a recheck if a build recompiles another applicable variant during analysis`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val release = detekt.root.resolve("app/build/release")
        val nested = compiledPackage(release)
        detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(release)))
        detekt.tools.reply = { request ->
            if (request.settings.errorsOnly) {
                RECOMPILES.first()(nested)
            }
            told()
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
    }

    @Test
    fun `requests a recheck if the compiler fails on a class deleted mid-run`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = {
            detekt.classes.deleteExisting()
            throw AssertionError("the diagnostic collector was interrupted")
        }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
    }

    @Test
    fun `requests a recheck if the compiler fails on rebuilt classes from another applicable variant`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val release = detekt.root.resolve("app/build/release")
        val nested = compiledPackage(release)
        detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(release)))
        detekt.tools.reply = { request ->
            if (request.settings.errorsOnly) {
                RECOMPILES.first()(nested)
                throw AssertionError("the diagnostic collector was interrupted")
            }
            told()
        }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
    }

    @Test
    fun `reports the compiler exception if the classpath has not changed since planning`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = { throw AssertionError("the diagnostic collector was interrupted") }

        val failure = assertThrows<AssertionError> { detekt.run() }

        assertThat(failure).hasMessageThat().isEqualTo("the diagnostic collector was interrupted")
    }

    @Test
    fun `fails with the tool's exception if the classpath has not changed since planning`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = { error("detekt broke") }

        val failure = assertThrows<IllegalStateException> { detekt.run() }

        assertThat(failure).hasMessageThat().isEqualTo("detekt broke")
    }

    @Test
    fun `suppresses compiler errors and requests a recheck if a build rewrites the classpath during analysis`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = {
            detekt.build.usual = detekt.compiled.copy(stamp = "second")
            erring(UNRESOLVED)
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.errors).isEmpty()
    }

    @Test
    fun `on a stable classpath, compiler errors degrade the run and show first error locations and classpath`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = { erring(MISMATCH, UNRESOLVED, UNRESOLVED.copy(line = 9)) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo("3 compiler errors, first at 3:18 Unresolved reference 'Api'.; 5:1 Return type mismatch: expected 'Int'.")
        assertThat(verdict.against).startsWith("${detekt.compiled.origin} debug, 0 of 0 boot and 1 of 1 entries there, stamp ")
        assertThat(verdict.errors.map { "${it.analyzer} ${it.rule} ${it.line}" })
            .containsExactly("kotlin UNRESOLVED_REFERENCE 3", "kotlin RETURN_TYPE_MISMATCH 5", "kotlin UNRESOLVED_REFERENCE 9")
            .inOrder()
        assertThat(verdict.compiler).isEqualTo(verdict.errors)
        assertThat(verdict.doubt).isNull()
        assertThat(verdict.unbuilt).isEmpty()
        assertThat(verdict.unsettled).isFalse()
    }

    @Test
    fun `reports missing classes and their build task for names declared in an unbuilt source set`() {
        val detekt = TypedDetekt(temporary, cli)
        val fixtures = detekt.root.resolve("app/src/testFixtures/kotlin")
        val shared = detekt.root.resolve("app/src/shared/kotlin")
        val other = detekt.root.resolve("app/src/other/kotlin")
        fixtures.resolve("app").createDirectories().resolve("Fixture.kt").writeText("package app\n\nclass Fixture\n")
        shared.resolve("app").createDirectories().resolve("Helpers.kt").writeText("package app\n\nfun helper(): Int = 1\n")
        other.resolve("app").createDirectories().resolve("Other.kt").writeText("package app\n\nclass Other\n")
        val filed = Unbuilt("app", "debug test fixtures", listOf(fixtures), FIXTURES_TASK, "")
        val declaring = Unbuilt("app", "debug shared classes", listOf(shared), null, "")
        val unrelated = Unbuilt("app", "debug other classes", listOf(other), ":app:compileOther", "")
        detekt.build.usual = detekt.compiled.copy(unbuilt = listOf(filed, declaring, unrelated))
        detekt.tools.reply = {
            erring(
                CompileError(3, 16, "Unresolved reference 'Fixture'.", "UNRESOLVED_REFERENCE"),
                UNRESOLVED.copy(message = "Unresolved reference 'helper'."),
            )
        }

        val verdict = detekt.run("package app\n\nfun made() = Fixture() to helper()\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not built here: the debug test fixtures of app ($FIXTURES_TASK builds them), the debug shared classes of app."
            )
        assertThat(verdict.unbuilt).containsExactly(filed, declaring).inOrder()
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler).isEmpty()
        assertThat(verdict.doubt).isNull()
    }

    @Test
    fun `attributes errors to the file if they name nothing in an unbuilt source set`() {
        val detekt = TypedDetekt(temporary, cli)
        val fixtures = detekt.root.resolve("app/src/testFixtures/kotlin")
        fixtures.resolve("app").createDirectories().resolve("Fixture.kt").writeText("package app\n\nclass Fixture\n")
        detekt.build.usual = detekt.compiled.copy(unbuilt = listOf(Unbuilt("app", "debug test fixtures", listOf(fixtures), FIXTURES_TASK, "")))
        detekt.tools.reply = { erring(MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.")
        assertThat(verdict.unbuilt).isEmpty()
        assertThat(verdict.errors.map { it.rule }).containsExactly("RETURN_TYPE_MISMATCH")
    }

    @Test
    fun `skips an in-scope library name and flags the next unresolved name as possibly generated`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("app/src/main/kotlin")
        val set = Unbuilt("app", "debug unit tests", listOf(sources), ":app:compileDebugUnitTestKotlin", "", true)
        detekt.build.usual = detekt.compiled.copy(generates = set)
        detekt.tools.reply = {
            erring(
                CompileError(3, 19, "Unresolved reference 'listOf'.", "UNRESOLVED_REFERENCE", true),
                CompileError(3, 28, "Unresolved reference 'DaggerApp'.", "UNRESOLVED_REFERENCE", false),
            )
        }

        val verdict = detekt.run("package app\n\nfun made(first: listOf, second: DaggerApp) = 1\n")
        detekt.build.usual = detekt.compiled
        detekt.run("package app\n\nfun made() = 2\n")

        val told =
            "No source file here declares DaggerApp. The build generates sources for the debug unit tests of app: if DaggerApp is one " +
                "it generates, :app:compileDebugUnitTestKotlin makes it, and the file is checked again here once that has run."
        assertThat(verdict.note)
            .isEqualTo("2 compiler errors, first at 3:19 Unresolved reference 'listOf'.; 3:28 Unresolved reference 'DaggerApp'. $told")
        assertThat(verdict.errors.map { it.message })
            .containsExactly("Unresolved reference 'listOf'.", "Unresolved reference 'DaggerApp'. $told")
            .inOrder()
        assertThat(detekt.tools.requests.map { it.settings.sought }).containsExactly(true, false).inOrder()
    }

    @Test
    fun `a built source set with codegen flags the first name missing from source as possibly generated`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("app/src/main/kotlin")
        sources.resolve("app").createDirectories().resolve("Known.kt").writeText("package app\n\nclass Other\n")
        val set = Unbuilt("app", "debug unit tests", listOf(sources), ":app:compileDebugUnitTestKotlin", "", true)
        detekt.build.usual = detekt.compiled.copy(generates = set)
        detekt.tools.reply = {
            erring(
                CompileError(3, 40, "Unresolved reference 'DaggerOther'.", "UNRESOLVED_REFERENCE"),
                CompileError(3, 26, "Unresolved reference 'DaggerApp'.", "UNRESOLVED_REFERENCE"),
                CompileError(3, 14, "Unresolved reference 'Known'.", "UNRESOLVED_REFERENCE"),
                MISMATCH,
            )
        }

        val verdict = detekt.run("package app\n\nfun made() = Known() to DaggerApp() to DaggerOther()\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        val told =
            "No source file here declares DaggerApp. The build generates sources for the debug unit tests of app: if DaggerApp is one " +
                "it generates, :app:compileDebugUnitTestKotlin makes it, and the file is checked again here once that has run."
        assertThat(verdict.unbuilt).isEmpty()
        assertThat(verdict.note)
            .isEqualTo(
                "4 compiler errors, first at 3:14 Unresolved reference 'Known'.; 3:26 Unresolved reference 'DaggerApp'.; " +
                    "3:40 Unresolved reference 'DaggerOther'. $told"
            )
        assertThat(verdict.errors.map { it.message })
            .containsExactly(
                "Unresolved reference 'Known'.",
                "Unresolved reference 'DaggerApp'. $told",
                "Unresolved reference 'DaggerOther'.",
                "Return type mismatch: expected 'Int'.",
            )
            .inOrder()
    }

    @Test
    fun `resolves a name from another source set by reading the source edited since compilation`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.fixtures()
        detekt.tools.reply =
            { request -> if (request.settings.beside.any { it.relPath == ORDERS }) told() else erring(UNINFERRED, ORDER, TOTAL) }

        val verdict = detekt.run(ORDERED)

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note).isNull()
        assertThat(detekt.tools.requests.map { request -> request.settings.beside.map { it.relPath } }).containsExactly(listOf(ORDERS))
    }

    @Test
    fun `reads potentially stale declarations of used names before other referenced sources`() {
        val detekt = TypedDetekt(temporary, cli)
        val fixtures = detekt.fixtures()
        val debug = detekt.root.resolve("app/src/debug/kotlin")
        val helpers = MAX_SOURCES_BESIDE + 6
        val directory = debug.resolve("app").createDirectories()
        repeat(helpers) { directory.resolve("Helper$it.kt").writeText("package app\n\nfun helper$it() = $it\n") }
        val usual = checkNotNull(detekt.build.usual)
        detekt.build.usual =
            usual.copy(
                sources = usual.sources + listOf(debug),
                stale = listOf(detekt.root.resolve(ORDERS), fixtures.sources.single().resolve("Gone.kt")),
            )
        val content = "package app\n\nfun checks() {\n    order { }\n${(0 until helpers).joinToString("") { "    helper$it()\n" }}}\n"

        val verdict = detekt.run(content)

        val beside = detekt.tools.requests.single().settings.beside.map { it.relPath }
        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(beside).hasSize(MAX_SOURCES_BESIDE)
        assertThat(beside).contains(ORDERS)
    }

    @Test
    fun `resolves other packages in an unbuilt source set and leaves only generated code unresolved`() {
        val detekt = TypedDetekt(temporary, TYPED_APP.format(cli).replace("app/src/main/kotlin", "app/src/behaviorTest/kotlin"))
        val roots = detekt.root.resolve("app/src/behaviorTest/kotlin")
        roots.resolve("other").createDirectories().resolve("Drawers.kt").writeText("package other\n\nobject Drawers\n")
        val file = "app/src/behaviorTest/kotlin/suite/DrawerTest.kt"
        roots.resolve("suite").createDirectories().resolve("DrawerTest.kt").writeText("")
        val set = Unbuilt("app", "debugBehaviorTest classes", listOf(roots), ":app:compileDebugBehaviorTestKotlin", "", true)
        detekt.build.usual = detekt.compiled.copy(sources = listOf(roots), unbuilt = listOf(set), generates = set)
        val content = "package suite\n\nimport other.Drawers\n\nval drawers = Drawers\nval graph = DaggerSuiteComponent.create()\n"
        detekt.tools.reply = { request ->
            val read = request.settings.own.any { it.relPath == "app/src/behaviorTest/kotlin/other/Drawers.kt" }
            val generated = CompileError(6, 13, "Unresolved reference 'DaggerSuiteComponent'.", "UNRESOLVED_REFERENCE")
            if (read) erring(generated) else erring(CompileError(3, 14, "Unresolved reference 'Drawers'.", "UNRESOLVED_IMPORT"), generated)
        }

        val verdict = (detekt.analyzer.plan(detekt.engine.target(file, content)) as Plan.Run).body()

        assertThat(detekt.tools.requests.last().settings.own.map { it.relPath }).contains("app/src/behaviorTest/kotlin/other/Drawers.kt")
        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .startsWith(
                "not built here: the debugBehaviorTest classes of app (:app:compileDebugBehaviorTestKotlin builds them)."
            )
        assertThat(verdict.note).doesNotContain("Drawers'")
        assertThat(verdict.note).doesNotContain("taken to be")
        assertThat(verdict.unbuilt).containsExactly(set)
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `compiler errors list assumed source roots when sync found none for the source set`() {
        val detekt = TypedDetekt(temporary, cli)
        val assumed = "The sources of app/src/suite are taken to be in its java and kotlin directories."
        detekt.build.usual = detekt.compiled.copy(assumed = assumed)
        detekt.tools.reply = { erring(CompileError(3, 14, "Unresolved reference 'Drawers'.", "UNRESOLVED_IMPORT")) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 3:14 Unresolved reference 'Drawers'. $assumed")
    }

    @Test
    fun `includes all other detekt task sources in rule checks and cache keys even when unreferenced`() {
        val detekt = TypedDetekt(temporary, cli)
        val main = detekt.root.resolve("app/src/main/kotlin/app").createDirectories()
        val sibling = main.resolve("Sibling.kt").also { it.writeText("package app\n\nclass Sibling {\n    fun member() = 1\n}\n") }
        main.resolve(SOURCE.substringAfterLast('/')).writeText(CONTENT)
        detekt.root.resolve("app/src/test/kotlin/app").createDirectories().resolve("Other.kt").writeText("package app\n\nfun other() = 2\n")
        detekt.tools.reply = { told(emptyList()) }

        val before = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT)) as Plan.Run
        val _ = before.body()
        sibling.writeText("package app\n\nclass Sibling {\n    fun member() = 3\n}\n")
        val after = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT)) as Plan.Run

        val settings = detekt.tools.requests.single().settings
        assertThat(settings.own.map { it.relPath }).containsExactly("app/src/main/kotlin/app/Sibling.kt")
        assertThat(settings.own.single().content).contains("fun member() = 1")
        assertThat(settings.beside).isEmpty()
        assertThat(after.fingerprint).isNotEqualTo(before.fingerprint)
    }

    @Test
    fun `reads a test suite source only with files from the detekt task covering its directory`() {
        val detekt = TypedDetekt(temporary, SUITE_APP.format(cli))
        val suite = "app/src/screenTest/kotlin/app"
        detekt.root.resolve(
            suite
        ).createDirectories().resolve("Steps.kt").writeText("package app\n\ninternal fun <R> onScreen(steps: () -> R): R = steps()\n")
        detekt.root.resolve("app/src/main/kotlin/app").createDirectories().resolve("Main.kt").writeText("package app\n\nfun main() = 1\n")
        detekt.tools.reply = { told(emptyList()) }
        val content = "package app\n\nfun checks() = onScreen { 1 }\n"

        val verdict = (detekt.analyzer.plan(detekt.engine.target("$suite/Checks.kt", content)) as Plan.Run).body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.single().settings.own.map { it.relPath }).containsExactly("$suite/Steps.kt")
    }

    @Test
    fun `scans detekt sources once and reads each file once at turn end, then repeats the plans next turn`() {
        val detekt = TypedDetekt(temporary, cli)
        val main = "app/src/main/kotlin/app"
        val directory = detekt.root.resolve(main).createDirectories()
        val files = (1..SET_FILES).map { "File$it.kt" }
        files.forEach { directory.resolve(it).writeText("package app\n\nfun ${it.removeSuffix(".kt").lowercase()}() = 1\n") }
        val ended = {
            SPANS.open().use { span ->
                val planned = span.during { files.map { detekt.analyzer.plan(detekt.engine.target("$main/$it", "package app\n")) } }
                listOf(WALKED, SOURCES, TASK_SOURCES).map(span::counted) to planned.map { (it as Plan.Run).fingerprint }
            }
        }

        val first = ended()
        val second = ended()

        assertThat(first.first).containsExactly(1, SET_FILES, 1).inOrder()
        assertThat(second.first).containsExactly(1, SET_FILES, 1).inOrder()
        assertThat(second.second).isEqualTo(first.second)
        assertThat(detekt.tools.requests).isEmpty()
    }

    @Test
    fun `reads no unchanged detekt sources at the next turn end and rereads only the changed file`() {
        val detekt = TypedDetekt(temporary, cli)
        val main = "app/src/main/kotlin/app"
        val directory = detekt.root.resolve(main).createDirectories()
        val files = (1..LARGE_SET).map { "File$it.kt" }
        files.forEach { directory.resolve(it).writeText("package app\n\nfun ${it.removeSuffix(".kt").lowercase()}() = 1\n") }
        detekt.engine.ahead = Duration.ofMinutes(1)
        val ended = {
            SPANS.open().use { span ->
                val planned = span.during { files.take(ENDED).map { detekt.analyzer.plan(detekt.engine.target("$main/$it", "package app\n")) } }
                listOf(WALKED, SOURCES).map(span::counted) to planned.map { (it as Plan.Run).fingerprint }
            }
        }

        val first = ended()
        val second = ended()
        directory.resolve(files.last()).writeText("package app\n\nfun rewritten() = 22\n")
        val third = ended()

        assertThat(first.first).containsExactly(1, LARGE_SET).inOrder()
        assertThat(second.first).containsExactly(1, 0).inOrder()
        assertThat(second.second).isEqualTo(first.second)
        assertThat(third.first).containsExactly(1, 1).inOrder()
        assertThat(third.second.toSet().intersect(first.second.toSet())).isEmpty()
        assertThat(detekt.tools.requests).isEmpty()
    }

    @Test
    fun `reports outrun if another file in the detekt task changes and replans with the new content`() {
        val detekt = TypedDetekt(temporary, cli)
        val helper = detekt.root.resolve("app/src/main/kotlin/app").createDirectories().resolve("Helper.kt")
        helper.writeText("package app\n\nfun helper() = 1\n")
        val planned = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT)) as Plan.Run
        helper.writeText("package app\n\nfun helper() = 22\n")

        val verdict = planned.body()
        val asked = detekt.tools.requests.size
        val next = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT)) as Plan.Run
        val after = next.body()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(listOf(verdict.outrun, verdict.unsettled)).containsExactly(true, true)
        assertThat(verdict.watch).isNull()
        assertThat(verdict.note)
            .isEqualTo(
                "app/src/main/kotlin/app/Helper.kt, which the file's detekt task reads with it, was written while the file waited to be analyzed"
            )
        assertThat(asked).isEqualTo(0)
        assertThat(next.fingerprint).isNotEqualTo(planned.fingerprint)
        assertThat(after.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.single().settings.own.single().content).isEqualTo("package app\n\nfun helper() = 22\n")
    }

    @Test
    fun `reports outrun when an input outside the detekt task changes after planning`() {
        val detekt = TypedDetekt(temporary, cli)
        val debug = detekt.root.resolve("app/src/debug/kotlin")
        val helper = debug.resolve("app").createDirectories().resolve("Helper.kt")
        helper.writeText("package app\n\nfun helper() = 1\n")
        detekt.build.usual = checkNotNull(detekt.build.usual).let { it.copy(sources = it.sources + listOf(debug)) }
        val content = "package app\n\nfun checks() = helper()\n"
        val planned = detekt.analyzer.plan(detekt.engine.target(SOURCE, content)) as Plan.Run
        helper.writeText("package app\n\nfun helper() = 22\n")

        val verdict = planned.body()
        val asked = detekt.tools.requests.size
        val after = (detekt.analyzer.plan(detekt.engine.target(SOURCE, content)) as Plan.Run).body()

        assertThat(listOf(verdict.outcome, verdict.outrun, verdict.unsettled)).containsExactly(Outcome.FAILED, true, true).inOrder()
        assertThat(verdict.note)
            .isEqualTo("app/src/debug/kotlin/app/Helper.kt, which the file is read beside, was written while the file waited to be analyzed")
        assertThat(asked).isEqualTo(0)
        assertThat(after.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.single().settings.beside.single().content).isEqualTo("package app\n\nfun helper() = 22\n")
    }

    @Test
    fun `uses the updated file if another file in the same detekt task changes after planning`() {
        val detekt = TypedDetekt(temporary, cli)
        val helper = detekt.root.resolve("app/src/main/kotlin/app").createDirectories().resolve("Helper.kt")
        helper.writeText("package app\n\nfun helper() = 1\n")
        val plans = AtomicInteger()
        val written =
            object : Analyzer by detekt.analyzer {
                override fun plan(target: Target): Plan =
                    detekt.analyzer.plan(target).also {
                        if (plans.getAndIncrement() == 0) {
                            helper.writeText("package app\n\nfun helper() = 22\n")
                        }
                    }
            }
        val scheduler =
            Scheduler(
                listOf(written),
                ResultCache(10),
                0,
                Stats(Journal(detekt.root.resolve("build"), "stats"), InstantSource.system()) { _, failure -> throw failure },
                SessionHistory(Duration.ofMinutes(1), InstantSource.system()),
                Holders(8),
                ::monotonic,
                Never,
                Duration.ofMinutes(5),
                {},
                {},
            ) { _, failure -> throw failure }

        val analysis = scheduler.submit(detekt.engine.target(SOURCE, CONTENT)).getValue(written.id).join()

        assertThat(analysis.verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(analysis.verdict.note).isNull()
        assertThat(plans.get()).isEqualTo(2)
        assertThat(detekt.tools.requests.single().settings.own.single().content).isEqualTo("package app\n\nfun helper() = 22\n")
    }

    @Test
    fun `reads all 30 files referenced by the target as the detekt task does`() {
        val detekt = TypedDetekt(temporary, cli)
        val main = detekt.root.resolve("app/src/main/kotlin/app").createDirectories()
        repeat(30) { main.resolve("Helper$it.kt").writeText("package app\n\nfun helper$it() = $it\n") }
        val content = "package app\n\nfun checks() {\n${(0 until 30).joinToString("") { "    helper$it()\n" }}}\n"

        val verdict = detekt.run(content)

        val settings = detekt.tools.requests.single().settings
        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(settings.own.map { it.relPath }).containsExactlyElementsIn(List(30) { "app/src/main/kotlin/app/Helper$it.kt" })
        assertThat(settings.beside).isEmpty()
    }

    @Test
    fun `keeps post-compile edits in the cache key even when many other files changed later`() {
        val detekt = TypedDetekt(temporary, cli)
        val main = detekt.root.resolve("app/src/main/kotlin/app").createDirectories()
        val files = (0 until 30).map { main.resolve("Helper$it.kt").also { file -> file.writeText("package app\n\nfun helper$it() = $it\n") } }
        files.forEachIndexed { index, file -> Files.setLastModifiedTime(file, FileTime.fromMillis(COMPILED + 1_000L * (index + 1))) }
        detekt.build.usual = detekt.compiled.copy(compiled = COMPILED)

        val before = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT)) as Plan.Run
        Files.setLastModifiedTime(files.first(), FileTime.fromMillis(COMPILED + 500))
        val after = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT)) as Plan.Run

        assertThat(after.fingerprint).isNotEqualTo(before.fingerprint)
    }

    @Test
    fun `defers analysis and reports the declaring file's first error if reading it leaves the name unresolved`() {
        val detekt = TypedDetekt(temporary, cli)
        val fixtures = detekt.fixtures()
        val gone = CompileError(3, 8, "Unresolved reference 'gone'.", "UNRESOLVED_IMPORT")
        detekt.tools.reply = { request -> if (request.path.endsWith(ORDERS)) erring(MISMATCH, gone) else erring(UNINFERRED, ORDER, TOTAL) }

        val verdict = detekt.run(ORDERED)

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the debug test fixtures of app are behind $ORDERS, which declares order ($FIXTURES_TASK compiles them). " +
                    "Read as source, $ORDERS did not give the compiler order, and has a compiler error of its own at 3:8: " +
                    "Unresolved reference 'gone'. Check again once they are compiled."
            )
        assertThat(verdict.unbuilt).containsExactly(fixtures.copy(behind = "$ORDERS, which declares order"))
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler).isEmpty()
        assertThat(verdict.doubt).isNull()
        assertThat(verdict.unsettled).isFalse()
        val own = detekt.tools.requests.last()
        assertThat(own.settings.errorsOnly).isTrue()
        assertThat(own.settings.beside.map { it.relPath }).containsExactly(SOURCE)
    }

    @Test
    fun `defers analysis when a file newer than the resource class declares an unresolved resource`() {
        val detekt = TypedDetekt(temporary, cli)
        val jar = detekt.root.resolve("app/build/r/release/R.jar").also { it.parent.createDirectories() }
        jar.writeText("")
        Files.setLastModifiedTime(jar, FileTime.fromMillis(COMPILED))
        val strings = "app/src/main/res/values/strings.xml"
        detekt.root.resolve(strings).also {
            it.parent.createDirectories()
        }.writeText("""<resources><string name="sent">Sent</string></resources>""")
        val set = Unbuilt("app", "release resource class", listOf(detekt.root.resolve("app/src/main/res")), ":app:generateReleaseRFile", "")
        detekt.build.usual = detekt.compiled.copy(resources = listOf(ResourceClass(set, jar)))
        detekt.tools.reply = { erring(CompileError(3, 30, "Unresolved reference 'sent'.", "UNRESOLVED_REFERENCE")) }

        val verdict = detekt.run("package app\n\nfun text(): Int = R.string.sent\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the release resource class of app is behind $strings, which declares sent " +
                    "(:app:generateReleaseRFile generates it). Check again once it is generated."
            )
        assertThat(verdict.unbuilt).containsExactly(set.copy(behind = "$strings, which declares sent"))
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler).isEmpty()
        assertThat(verdict.doubt).isNull()
    }

    @Test
    fun `defers analysis and explains why source cannot resolve an import from a package with no compiled classes`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("lib/src/testFixtures/kotlin")
        sources.resolve("fresh/pages").createDirectories().resolve("Pages.kt").writeText("package fresh.pages\n\nfun page() = 1\n")
        val lib = Unbuilt("lib", "test fixtures", listOf(sources), ":lib:compileTestFixturesKotlin", "")
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(lib, COMPILED, detekt.root)))
        val errors =
            listOf(
                CompileError(3, 8, "Unresolved reference 'fresh'.", "UNRESOLVED_IMPORT"),
                CompileError(4, 8, "Unresolved reference 'gone'.", "UNRESOLVED_IMPORT"),
                CompileError(6, 19, "Unresolved reference 'page'.", "UNRESOLVED_REFERENCE"),
            )
        detekt.tools.reply = { erring(*errors.toTypedArray()) }

        val verdict = detekt.run("package app\n\nimport fresh.pages.page\nimport gone.other\n\nfun shown(): Int = page()\n")

        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the test fixtures of lib are behind lib/src/testFixtures/kotlin/fresh/pages/Pages.kt, which declares page " +
                    "(:lib:compileTestFixturesKotlin compiles them). Read as source, lib/src/testFixtures/kotlin/fresh/pages/Pages.kt did not " +
                    "give the compiler page: the compiler knows a package from the classes it has of it, and has none of fresh.pages. " +
                    "Check again once they are compiled."
            )
        assertThat(detekt.tools.requests).hasSize(1)
    }

    @Test
    fun `defers analysis if reading newer source in another module still leaves a member unresolved`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("lib/src/main/kotlin")
        val api = sources.resolve("lib").createDirectories().resolve("Api.kt")
        api.writeText("package lib\n\nobject Api {\n    fun two() = 2\n\n    fun three() = 3\n}\n")
        val lib = Unbuilt("lib", "classes", listOf(sources), ":lib:compileKotlin", "tools")
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(lib, COMPILED, detekt.root)))
        val three = CompileError(5, 24, "Unresolved reference 'three'.", "UNRESOLVED_REFERENCE")
        detekt.tools.reply = { request -> if (request.path.endsWith("Api.kt")) told() else erring(three) }

        val verdict = detekt.run("package app\n\nimport lib.Api\n\nfun three(): Int = Api.three()\n")

        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind lib/src/main/kotlin/lib/Api.kt, which declares three " +
                    "(:lib:compileKotlin in the build at tools compiles them). Read as source, lib/src/main/kotlin/lib/Api.kt did not give " +
                    "the compiler three. Check again once they are compiled."
            )
        assertThat(verdict.unbuilt).containsExactly(lib.copy(behind = "lib/src/main/kotlin/lib/Api.kt, which declares three"))
        assertThat(verdict.errors).isEmpty()
    }

    @Test
    fun `a newer member declaration flags the stale jar and its task but omits other compilers' directories`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("lib/src/main/kotlin")
        val api = sources.resolve("lib").createDirectories().resolve("Api.kt")
        api.writeText("package lib\n\nobject Api {\n    fun two() = 2\n\n    fun three() = 3\n}\n")
        val lib = Unbuilt("lib", "classes", listOf(sources), ":lib:compileKotlin", "tools")
        val jar = detekt.root.resolve("lib/build/libs/lib.jar")
        val kotlin = detekt.root.resolve("lib/build/classes/kotlin/main")
        val java = Held(detekt.root.resolve("lib/build/classes/java/main"), COMPILED, ":lib:compileJava")
        val older = listOf(Held(jar, COMPILED, ":lib:jar"), java, Held(kotlin, 0, ":lib:compileKotlin"))
        val newer = listOf(Held(jar, Long.MAX_VALUE, ":lib:jar"), java, Held(kotlin, Long.MAX_VALUE, ":lib:compileKotlin"))
        val three = CompileError(5, 24, "Unresolved reference 'three'.", "UNRESOLVED_REFERENCE")
        detekt.tools.reply = { request -> if (request.path.endsWith("Api.kt")) told() else erring(three) }
        val content = "package app\n\nimport lib.Api\n\nfun three(): Int = Api.three()\n"

        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(lib, COMPILED, detekt.root, held = older)))
        val behind = detekt.run(content)
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(lib, COMPILED, detekt.root, held = newer)))
        val lacking = detekt.run(content)

        val declared = "not analyzed yet: the classes of lib are behind lib/src/main/kotlin/lib/Api.kt, which declares three"
        val read = "Read as source, lib/src/main/kotlin/lib/Api.kt did not give the compiler three. Check again once they are compiled."
        assertThat(behind.note).isEqualTo("$declared, in lib/build/libs/lib.jar (:lib:jar in the build at tools writes it). $read")
        assertThat(lacking.note)
            .isEqualTo(
                "$declared, in lib/build/libs/lib.jar (:lib:jar in the build at tools writes it) " +
                    "and lib/build/classes/kotlin/main (:lib:compileKotlin in the build at tools writes it). $read"
            )
        assertThat(behind.unbuilt).containsExactly(lib.copy(task = ":lib:jar", behind = "lib/src/main/kotlin/lib/Api.kt, which declares three"))
    }

    @Test
    fun `defers analysis and names the jar and rebuild task if the file compiles only against the stale jar`() {
        val detekt = TypedDetekt(temporary, cli)
        val lib = detekt.changed()
        val jar = Held(detekt.root.resolve("lib/build/libs/lib.jar"), COMPILED, ":lib:jar")
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"), built = listOf(Built(lib, COMPILED, detekt.root, held = listOf(jar))))
        val finding = ToolFinding("MagicNumber", "This is a magic number.", SOURCE, 3, 30, "Error")
        detekt.tools.reply = { apart(listOf(finding)) }

        val verdict = detekt.run(USING)

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind $CHANGED, in lib/build/libs/lib.jar (:lib:jar writes it). " +
                    "Read as source, $CHANGED gives the file 2 compiler errors that it does not have against those classes, " +
                    "first at 5:1 Return type mismatch: expected 'Int'. Check again once they are compiled."
            )
        assertThat(verdict.unbuilt).containsExactly(lib.copy(task = ":lib:jar", behind = CHANGED))
        assertThat(verdict.findings + verdict.errors).isEmpty()
        assertThat(detekt.tools.requests.single().settings.beside.map { it.relPath }).containsExactly(CHANGED)
    }

    @Test
    fun `reports the compile task or just the newer source if only the compiled classes work`() {
        val detekt = TypedDetekt(temporary, cli)
        val lib = detekt.changed()
        val debug = detekt.root.resolve("app/src/debug/kotlin")
        val beside = "app/src/debug/kotlin/app/Beside.kt"
        detekt.root.resolve(beside).also { it.parent.createDirectories() }.writeText("package app\n\nfun beside(): Long = 2\n")
        detekt.tools.reply = { apart(emptyList()) }
        val read =
            "gives the file 2 compiler errors that it does not have against those classes, first at 5:1 Return type mismatch: expected 'Int'."

        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"), built = listOf(Built(lib, COMPILED, detekt.root)))
        val tasked = detekt.run(USING)
        detekt.build.usual = detekt.compiled.copy(sources = detekt.compiled.sources + listOf(debug), compiled = COMPILED)
        val own = detekt.run("package app\n\nfun two(): Int = beside()\n")

        assertThat(tasked.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind $CHANGED (:lib:compileKotlin compiles them). " +
                    "Read as source, $CHANGED $read Check again once they are compiled."
            )
        assertThat(tasked.unbuilt).containsExactly(lib.copy(behind = CHANGED))
        assertThat(own.note)
            .isEqualTo(
                "not analyzed yet: the classes the file compiles against are behind $beside. " +
                    "Read as source, $beside $read Check again once they are compiled."
            )
        assertThat(own.unbuilt).isEmpty()
    }

    @Test
    fun `accepts a file that compiles against newer classes even if the corresponding source causes errors`() {
        val detekt = TypedDetekt(temporary, cli)
        val lib = detekt.changed()
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"), built = listOf(Built(lib, Long.MAX_VALUE, detekt.root)))
        detekt.build.differing = listOf(CHANGED)
        val finding = ToolFinding("MagicNumber", "This is a magic number.", SOURCE, 3, 30, "Error")
        detekt.tools.reply = { apart(listOf(finding)) }

        val verdict = detekt.run(USING)

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { it.rule }).containsExactly("MagicNumber")
        assertThat(detekt.tools.requests.single().settings.beside.map { it.relPath }).containsExactly(CHANGED)
    }

    @Test
    fun `above the source limit, hides all stale classes and reads only referenced sources`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.outrun(OUTRUN)
        detekt.tools.reply = { told() }

        val verdict = detekt.run("package app\n\nfun two(): Long = lib.Api3.two()\n")

        val settings = detekt.tools.requests.single().settings
        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note).isNull()
        assertThat(settings.beside.map { it.relPath }).containsExactly("$OUTRUN_IN/Api3.kt")
        assertThat(settings.withheld).containsExactlyElementsIn((0 until OUTRUN).flatMap { listOf("lib/Api$it", "lib/Api${it}Kt") })
    }

    @Test
    fun `reads only planned files and skips declaration lookups when all names resolve`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.outrun(OUTRUN)
        detekt.tools.reply = { told() }
        val plan = detekt.analyzer.plan(detekt.engine.target(SOURCE, "package app\n\nfun two(): Long = 2\n")) as Plan.Run

        val read =
            SPANS.open().use { span ->
                span.during { plan.body() }
                span.counted(SOURCES)
            }

        assertThat(read).isEqualTo(MAX_SOURCES_BESIDE)
        assertThat(detekt.tools.requests).hasSize(1)
    }

    @Test
    fun `hides no classes when all newer sources fit within the limit`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.outrun(MAX_SOURCES_BESIDE)
        detekt.tools.reply = { told() }

        val verdict = detekt.run("package app\n\nfun two(): Long = lib.Api3.two()\n")

        val settings = detekt.tools.requests.single().settings
        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(settings.beside).hasSize(MAX_SOURCES_BESIDE)
        assertThat(settings.withheld).isEmpty()
    }

    @Test
    fun `loads the source for a hidden class used through an inferred type`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.outrun(OUTRUN)
        val kept =
            CompileError(
                3,
                30,
                "Cannot access class 'lib.Api7'. Check your module classpath for missing or conflicting dependencies.",
                "MISSING_DEPENDENCY_CLASS"
            )
        detekt.tools.reply = { request -> if (request.settings.beside.any { it.relPath.endsWith("/Api7.kt") }) told() else erring(kept) }

        val verdict = detekt.run("package app\n\nfun two(): Long = lib.Api3.made().two()\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.map { request -> request.settings.beside.map { it.relPath } })
            .containsExactly(listOf("$OUTRUN_IN/Api3.kt"), listOf("$OUTRUN_IN/Api3.kt", "$OUTRUN_IN/Api7.kt"))
            .inOrder()
    }

    @Test
    fun `defers analysis and withholds compiler errors while classes are hidden`() {
        val detekt = TypedDetekt(temporary, cli)
        val lib = detekt.outrun(OUTRUN)
        detekt.tools.reply = { erring(MISMATCH) }

        val verdict = detekt.run("package app\n\nfun two(): Int = lib.Api3.two()\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind $OUTRUN_IN/Api${OUTRUN - 1}.kt (:lib:compileKotlin compiles them). " +
                    "$OUTRUN files were written since the classes the file compiles against were compiled: kept from their classes and " +
                    "read beside 1 of them as source, the file has 1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'. " +
                    "Check again once they are compiled."
            )
        assertThat(verdict.unbuilt).containsExactly(lib.copy(behind = "$OUTRUN_IN/Api${OUTRUN - 1}.kt"))
        assertThat(verdict.findings + verdict.errors + verdict.compiler).isEmpty()
    }

    @Test
    fun `defers analysis without calling the tool if reachable newer sources exceed the limit`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.outrun(OUTRUN)
        detekt.tools.reply = { told() }
        val content = "package app\n\nfun all() = listOf(${(0 until OUTRUN).joinToString { "lib.Api$it" }})\n"

        val verdict = detekt.run(content)

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind $OUTRUN_IN/Api${OUTRUN - 1}.kt (:lib:compileKotlin compiles them). " +
                    "$OUTRUN files were written since the classes the file compiles against were compiled: source may lead from the file " +
                    "to $OUTRUN of them, and $MAX_SOURCES_BESIDE are read as source. Check again once they are compiled."
            )
        assertThat(detekt.tools.requests).isEmpty()
    }

    @Test
    fun `with classes hidden, reads transitive sources and skips extra lookups on the next run`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.outrun(OUTRUN)
        val directory = detekt.root.resolve(OUTRUN_IN)
        directory.resolve("Api3.kt").writeText("package lib\n\nobject Api3 : Api9Base() {\n    fun two(): Long = 2\n}\n")
        directory.resolve("Api9.kt").writeText("package lib\n\nopen class Api9Base\n")
        detekt.still()
        detekt.tools.reply = { told() }
        val counted = { work: () -> Unit ->
            SPANS.open().use { span ->
                span.during(work)
                span.counted(SOURCES)
            }
        }
        val checked = {
            lateinit var plan: Plan.Run
            val planning =
                counted {
                    plan =
                        detekt.analyzer.plan(detekt.engine.target(SOURCE, "package app\n\nval three = lib.Api3\n")) as Plan.Run
                }
            listOf(planning, counted { assertThat(plan.body().outcome).isEqualTo(Outcome.OK) })
        }

        val first = checked()
        val second = checked()

        assertThat(detekt.tools.requests.map { request -> request.settings.beside.map { it.relPath } }.distinct())
            .containsExactly(listOf("$OUTRUN_IN/Api3.kt", "$OUTRUN_IN/Api9.kt"))
        assertThat(first).containsExactly(MAX_SOURCES_BESIDE, MAX_SOURCES_BESIDE + 2).inOrder()
        assertThat(second).containsExactly(0, 2).inOrder()
    }

    @Test
    fun `defers analysis until a stale Java dependency is rebuilt even if the file compiles`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("app/src/testFixtures/java")
        val file = "app/src/testFixtures/java/fixtures/Legacy.java"
        val legacy = detekt.root.resolve(file).also { it.parent.createDirectories() }
        legacy.writeText("package fixtures;\n\npublic class Legacy {\n    public static int three() {\n        return 3;\n    }\n}\n")
        val set = Unbuilt("app", "debug test fixtures", listOf(sources), FIXTURES_TASK, "")
        val javac = ":app:compileDebugTestFixturesJavaWithJavac"
        val held = listOf(Held(detekt.root.resolve("app/build/fixtures/java"), COMPILED, javac))
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(set, COMPILED, detekt.root, held = held)))
        detekt.tools.reply = { told(listOf(ToolFinding("MagicNumber", "a number", SOURCE, 5, 1, "error"))) }
        val target = detekt.engine.target(SOURCE, "package app\n\nimport fixtures.Legacy\n\nfun three(): Int = Legacy.three()\n")

        val behind = detekt.analyzer.plan(target) as Plan.Run
        val verdict = behind.body()
        Files.setLastModifiedTime(legacy, FileTime.fromMillis(COMPILED - 1_000))
        val compiled = detekt.analyzer.plan(target) as Plan.Run
        val after = compiled.body()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the debug test fixtures of app are behind $file, which declares Legacy, " +
                    "in app/build/fixtures/java ($javac writes it). " +
                    "$file is Java, which is not read as source. Check again once they are built. $RERUN"
            )
        assertThat(verdict.unbuilt).containsExactly(set.copy(task = javac, behind = "$file, which declares Legacy"))
        assertThat(verdict.findings.map { it.rule }).containsExactly("MagicNumber")
        assertThat(after.outcome).isEqualTo(Outcome.OK)
        assertThat(after.note).isNull()
        assertThat(compiled.fingerprint).isNotEqualTo(behind.fingerprint)
    }

    @Test
    fun `reports the stale jar and its task instead of the compiler task for a newer Java class`() {
        val detekt = TypedDetekt(temporary, cli)
        val file = "lib/src/main/java/lib/Legacy.java"
        detekt.root.resolve(file).also { it.parent.createDirectories() }.writeText("package lib;\n\npublic class Legacy {\n}\n")
        val held =
            listOf(
                Held(detekt.root.resolve("lib/build/libs/lib.jar"), COMPILED, ":lib:jar"),
                Held(Path.of("/elsewhere/lib/generated.jar"), COMPILED - 1, null),
                Held(detekt.root.resolve("lib/build/classes/java/main"), Long.MAX_VALUE, ":lib:compileJava"),
            )
        val lib = detekt.lib.copy(sources = listOf(detekt.root.resolve("lib/src/main/java")))
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(lib, COMPILED - 1, detekt.root, held = held)))
        detekt.tools.reply = { told() }

        val verdict = detekt.run("package app\n\nimport lib.Legacy\n\nfun legacy(): Legacy = Legacy()\n")

        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind $file, which declares Legacy, in lib/build/libs/lib.jar (:lib:jar writes it) " +
                    "and /elsewhere/lib/generated.jar (no sync read which task writes it). " +
                    "$file is Java, which is not read as source. Check again once they are built. $RERUN"
            )
        assertThat(verdict.unbuilt).containsExactly(lib.copy(task = ":lib:jar", behind = "$file, which declares Legacy"))
    }

    @Test
    fun `replans a file blocked on a Java class once its jar is rebuilt`() {
        val detekt = TypedDetekt(temporary, cli)
        val file = "lib/src/main/java/lib/Legacy.java"
        detekt.root.resolve(file).also { it.parent.createDirectories() }.writeText("package lib;\n\npublic class Legacy {\n}\n")
        val lib = detekt.lib.copy(sources = listOf(detekt.root.resolve("lib/src/main/java")))
        val jar = detekt.root.resolve("lib/build/libs/lib.jar")
        val target = detekt.engine.target(SOURCE, "package app\n\nimport lib.Legacy\n\nfun legacy(): Legacy = Legacy()\n")
        val planned = { written: Long ->
            detekt.build.usual =
                detekt.compiled.copy(built = listOf(Built(lib, COMPILED, detekt.root, held = listOf(Held(jar, written, ":lib:jar")))))
            detekt.analyzer.plan(target) as Plan.Run
        }

        val first = planned(COMPILED)
        val same = planned(COMPILED)
        val rewritten = planned(COMPILED + 1_000)

        assertThat(same.fingerprint).isEqualTo(first.fingerprint)
        assertThat(rewritten.fingerprint).isNotEqualTo(first.fingerprint)
    }

    @Test
    fun `an older jar is current if it matches freshly compiled Java bytecode or is a resource class jar`() {
        val detekt = TypedDetekt(temporary, JAVA_APP.format(cli))
        val file = "app/src/testFixtures/java/fixtures/Legacy.java"
        val legacy = detekt.root.resolve(file).also { it.parent.createDirectories() }
        legacy.writeText("package fixtures;\n\npublic class Legacy {\n}\n")
        Files.setLastModifiedTime(legacy, FileTime.fromMillis(COMPILED + 10_000))
        val jar = detekt.root.resolve("app/build/fixtures.jar")
        ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
            listOf(
                "fixtures/Legacy.class" to "outer",
                "fixtures/Legacy\$Inner.class" to "inner",
                "fixtures/LegacyOther.class" to "other"
            ).forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        val set = Unbuilt("app", "debug test fixtures", listOf(detekt.root.resolve("app/src/testFixtures/java")), FIXTURES_TASK, "")
        val generated = detekt.root.resolve("app/build/R.jar")
        val held = listOf(Held(jar, COMPILED, null), Held(generated, COMPILED, null))
        val resources = listOf(ResourceClass(Unbuilt("app", "debug resource class", emptyList(), null, ""), generated))
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(set, COMPILED, detekt.root, held = held)), resources = resources)
        detekt.tools.reply = { told() }
        val target = detekt.engine.target(SOURCE, "package app\n\nimport fixtures.Legacy\n\nfun legacy(): Legacy = Legacy()\n")
        val compiled = detekt.root.resolve("app/build/fixtures/java/fixtures").createDirectories()
        fun write(name: String, content: String, written: Long) {
            compiled.resolve(name).writeText(content)
            Files.setLastModifiedTime(compiled.resolve(name), FileTime.fromMillis(written))
        }
        val planned = { detekt.analyzer.plan(target) as Plan.Run }

        val uncompiled = planned()
        write("Legacy.class", "outer", COMPILED + 11_000)
        val lacking = planned().body()
        write("Legacy\$Inner.class", "changed", COMPILED + 11_000)
        val differing = planned().body()
        write("Legacy\$Inner.class", "inner", COMPILED + 10_000)
        val early = planned().body()
        write("Legacy\$Inner.class", "inner", COMPILED + 11_000)
        val current = planned()

        val waiting =
            "not analyzed yet: the debug test fixtures of app are behind $file, which declares Legacy, " +
                "in app/build/fixtures.jar (no sync read which task writes it). " +
                "$file is Java, which is not read as source. Check again once they are built. $RERUN"
        assertThat(listOf(uncompiled.body().note, lacking.note, differing.note, early.note)).containsExactly(waiting, waiting, waiting, waiting)
        assertThat(current.body().note).isNull()
        assertThat(current.body().outcome).isEqualTo(Outcome.OK)
        assertThat(current.fingerprint).isNotEqualTo(uncompiled.fingerprint)
    }

    @Test
    fun `a fresh Java class keeps its directory current even if another class is older`() {
        val detekt = TypedDetekt(temporary, cli)
        val file = "lib/src/main/java/lib/Legacy.java"
        val legacy = detekt.root.resolve(file).also { it.parent.createDirectories() }
        legacy.writeText("package lib;\n\npublic class Legacy {\n}\n")
        Files.setLastModifiedTime(legacy, FileTime.fromMillis(COMPILED + 10_000))
        val lib = detekt.lib.copy(sources = listOf(detekt.root.resolve("lib/src/main/java")))
        val classes = detekt.root.resolve("lib/build/classes/java/main")
        val compiled = classes.resolve("lib").createDirectories().resolve("Legacy.class").also { it.writeText("") }
        detekt.build.usual =
            detekt.compiled.copy(built = listOf(Built(lib, COMPILED, detekt.root, held = listOf(Held(classes, COMPILED, ":lib:compileJava")))))
        detekt.tools.reply = { told() }
        val content = "package app\n\nimport lib.Legacy\n\nfun legacy(): Legacy = Legacy()\n"

        Files.setLastModifiedTime(compiled, FileTime.fromMillis(COMPILED + 10_000))
        val behind = detekt.run(content)
        Files.setLastModifiedTime(compiled, FileTime.fromMillis(COMPILED + 11_000))
        val current = detekt.run(content)

        assertThat(behind.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind $file, which declares Legacy, " +
                    "in lib/build/classes/java/main (:lib:compileJava writes it). " +
                    "$file is Java, which is not read as source. Check again once they are built. $RERUN"
            )
        assertThat(current.outcome).isEqualTo(Outcome.OK)
        assertThat(current.note).isNull()
    }

    @Test
    fun `a nonempty directory missing a Java type stays stale even if another has a fresh copy`() {
        val detekt = TypedDetekt(temporary, cli)
        val file = "lib/src/main/java/lib/Legacy.java"
        val legacy = detekt.root.resolve(file).also { it.parent.createDirectories() }
        legacy.writeText("package lib;\n\npublic class Legacy {\n}\n")
        Files.setLastModifiedTime(legacy, FileTime.fromMillis(COMPILED + 10_000))
        val lib = detekt.lib.copy(sources = listOf(detekt.root.resolve("lib/src/main/java")))
        val java = detekt.root.resolve("lib/build/classes/java/main")
        val compiled = java.resolve("lib").createDirectories().resolve("Legacy.class").also { it.writeText("") }
        Files.setLastModifiedTime(compiled, FileTime.fromMillis(COMPILED + 11_000))
        val kotlin = Held(detekt.root.resolve("lib/build/classes/kotlin/main"), COMPILED, ":lib:compileKotlin")
        val empty = Held(detekt.root.resolve("lib/build/classes/groovy/main"), 0, ":lib:compileGroovy")
        val held = { others: List<Held> -> Built(lib, COMPILED, detekt.root, held = others + Held(java, COMPILED, ":lib:compileJava")) }
        detekt.tools.reply = { told() }
        val content = "package app\n\nimport lib.Legacy\n\nfun legacy(): Legacy = Legacy()\n"

        detekt.build.usual = detekt.compiled.copy(built = listOf(held(listOf(kotlin, empty))))
        val behind = detekt.run(content)
        detekt.build.usual = detekt.compiled.copy(built = listOf(held(listOf(empty))))
        val current = detekt.run(content)

        assertThat(behind.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind $file, which declares Legacy, " +
                    "in lib/build/classes/kotlin/main (:lib:compileKotlin writes it). " +
                    "$file is Java, which is not read as source. Check again once they are built. $RERUN"
            )
        assertThat(current.outcome).isEqualTo(Outcome.OK)
        assertThat(current.note).isNull()
    }

    @Test
    fun `a stale Java class blocks only files that use it and reports when the producing task is unknown`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("lib/src/main/java")
        val file = "lib/src/main/java/lib/Legacy.java"
        detekt.root.resolve(file).also { it.parent.createDirectories() }.writeText("package lib;\n\npublic class Legacy {\n}\n")
        val lib = Unbuilt("lib", "classes", listOf(sources), ":lib:compileKotlin", "")
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(lib, COMPILED, detekt.root)))
        detekt.tools.reply = { told() }

        val using = detekt.run("package app\n\nimport lib.Legacy\n\nfun legacy(): Legacy = Legacy()\n")
        val other = detekt.run("package app\n\nimport lib.Api\n\nfun two(): Int = Api.two()\n")

        assertThat(using.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind $file, which declares Legacy (no sync read which task writes them). " +
                    "$file is Java, which is not read as source. Check again once they are built. $RERUN"
            )
        assertThat(using.unbuilt).containsExactly(lib.copy(task = null, behind = "$file, which declares Legacy"))
        assertThat(other.outcome).isEqualTo(Outcome.OK)
        assertThat(other.note).isNull()
    }

    @Test
    fun `looks up a member in source newer than its module's classes even if only the member is named`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("lib/src/main/kotlin")
        val deep = sources.resolve("lib/deep").createDirectories().resolve("Deep.kt")
        deep.writeText("package lib.deep\n\nclass Deep {\n    fun three() = 3\n}\n")
        val lib = Unbuilt("lib", "classes", listOf(sources), null, "")
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(lib, Long.MAX_VALUE, detekt.root)))
        detekt.build.differing =
            listOf(
                "lib/src/main/kotlin/lib/deep/Deep.kt",
                "lib/src/main/kotlin/lib/deep/Gone.kt",
                "lib/src/main/kotlin/lib/deep/notes.md",
                "other/src/main/kotlin/Other.kt",
            )
        val three = CompileError(3, 27, "Unresolved reference 'three'.", "UNRESOLVED_REFERENCE")
        detekt.tools.reply = { request -> if (request.path.endsWith("Deep.kt")) error("the tool failed") else erring(three) }
        val content = "package app\n\nfun three(): Int = made().three()\n"

        val compiled = detekt.run(content)
        val before = detekt.analyzer.plan(detekt.engine.target(SOURCE, content)) as Plan.Run
        detekt.build.usual = detekt.compiled.copy(built = listOf(Built(lib, COMPILED, detekt.root)))
        val after = detekt.analyzer.plan(detekt.engine.target(SOURCE, content)) as Plan.Run
        val behind = after.body()
        detekt.tools.reply = { request -> if (request.settings.beside.isEmpty()) erring(three) else told() }
        val resolved = detekt.run(content)

        assertThat(compiled.note).isEqualTo("1 compiler errors, first at 3:27 Unresolved reference 'three'.")
        assertThat(behind.note)
            .isEqualTo(
                "not analyzed yet: the classes of lib are behind lib/src/main/kotlin/lib/deep/Deep.kt, which declares three. " +
                    "Read as source, lib/src/main/kotlin/lib/deep/Deep.kt did not give the compiler three. Check again once they are compiled."
            )
        assertThat(after.fingerprint).isNotEqualTo(before.fingerprint)
        assertThat(resolved.outcome).isEqualTo(Outcome.OK)
    }

    @Test
    fun `uses another module's source if newer than its classes even when git reports no change`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("lib/src/main/kotlin")
        val deep = sources.resolve("lib/deep").createDirectories().resolve("Deep.kt")
        deep.writeText("package lib.deep\n\nclass Deep {\n    fun three() = 3\n}\n")
        val written = Files.getLastModifiedTime(deep).toMillis()
        val lib = Unbuilt("lib", "classes", listOf(sources), null, "")
        val built = Built(lib, written + 1, detekt.root, listOf(detekt.root.resolve("lib/src/main")), written)
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"), built = listOf(built))
        val three = CompileError(3, 27, "Unresolved reference 'three'.", "UNRESOLVED_REFERENCE")
        detekt.tools.reply = { request -> if (request.settings.beside.isEmpty()) erring(three) else told() }

        val verdict = detekt.run("package app\n\nfun three(): Int = made().three()\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.single().settings.beside.map { it.relPath }).containsExactly("lib/src/main/kotlin/lib/deep/Deep.kt")
    }

    @Test
    fun `skips git changes as source when the module's classes are newer`() {
        val detekt = TypedDetekt(temporary, cli)
        val sources = detekt.root.resolve("lib/src/main/kotlin")
        sources.resolve("lib").createDirectories().resolve("Api.kt").writeText("package lib\n\nobject Api\n")
        val lib = Unbuilt("lib", "classes", listOf(sources), null, "")
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"), built = listOf(Built(lib, Long.MAX_VALUE, detekt.root)))
        detekt.build.differing = listOf("lib/src/main/kotlin/lib/Api.kt")

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.single().settings.beside).isEmpty()
    }

    @Test
    fun `uses source if the other checkout's copy differs or is newer than the classes it built`() {
        val detekt = TypedDetekt(temporary, cli)
        val lender = temporary.resolve("lender").createDirectories().toRealPath()
        val sources = detekt.root.resolve("lib/src/main/kotlin")
        val copies =
            listOf("Same", "Changed", "Later", "Alone").associateWith { name ->
                val relPath = "lib/src/main/kotlin/lib/$name.kt"
                detekt.root.resolve(relPath).also { it.parent.createDirectories() }.writeText("package lib\n\nclass $name\n")
                lender.resolve(relPath).also { it.parent.createDirectories() }
            }
        copies.getValue("Same").writeText("package lib\n\nclass Same\n")
        copies.getValue("Changed").writeText("package lib\n\nclass Changed {\n    fun was() = 1\n}\n")
        copies.getValue("Later").writeText("package lib\n\nclass Later\n")
        listOf("Same", "Changed").forEach { Files.setLastModifiedTime(copies.getValue(it), FileTime.fromMillis(COMPILED - 1)) }
        val lib = Unbuilt("lib", "classes", listOf(sources), ":lib:compileKotlin", "")
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"), built = listOf(Built(lib, COMPILED, lender)))

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.single().settings.beside.map { it.relPath })
            .containsExactly("lib/src/main/kotlin/lib/Alone.kt", "lib/src/main/kotlin/lib/Changed.kt", "lib/src/main/kotlin/lib/Later.kt")
            .inOrder()
    }

    @Test
    fun `git changes alone do not trigger source reads for a module whose classes are off the classpath`() {
        val detekt = TypedDetekt(temporary, cli)
        val api = "lib/src/main/kotlin/lib/Api.kt"
        detekt.root.resolve(api).also { it.parent.createDirectories() }.writeText("package lib\n\nobject Api\n")
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"))
        detekt.build.differing = listOf(api)

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.single().settings.beside).isEmpty()
    }

    @Test
    fun `a clean result warns the agent once when class freshness cannot be verified`() {
        val detekt = TypedDetekt(temporary, cli)
        val untimed = "cannot tell whether the classes of lib are behind their sources, as nothing says when they were compiled"
        val unread = "cannot tell whether the classes of kit are behind their sources, as no sync read what they are compiled from"
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib", "kit"), unsure = listOf(untimed, unread))

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note).isEqualTo("$untimed; $unread")
        assertThat(
            verdict.unchecked
        ).isEqualTo(Unchecked("app", listOf("findings that depend on classes that may be behind their sources"), null))
    }

    @Test
    fun `returns compiler errors on request with a warning that class freshness is unknown`() {
        val detekt = TypedDetekt(temporary, cli)
        val untimed = "cannot tell whether the classes of lib are behind their sources, as nothing says when they were compiled"
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"), unsure = listOf(untimed))
        detekt.tools.reply = { erring(MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler).hasSize(1)
        assertThat(verdict.doubt).isEqualTo(untimed)
    }

    @Test
    fun `names the file skipped because too many files declare the unresolved name`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.fixtures()
        val debug = detekt.root.resolve("app/src/debug/kotlin")
        val declaring = MAX_SOURCES_BESIDE * 2
        val orders = debug.resolve("app").createDirectories()
        repeat(declaring) { orders.resolve("Order$it.kt").writeText("package app\n\nclass Order$it {\n    fun order() = $it\n}\n") }
        val usual = checkNotNull(detekt.build.usual)
        detekt.build.usual = usual.copy(sources = usual.sources + listOf(debug))
        detekt.tools.reply = { erring(ORDER) }
        val content = "package app\n\nfun checks() {\n    order { }\n    listOf(${(0 until declaring).joinToString { "Order$it()" }})\n}\n"

        val verdict = detekt.run(content)

        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the debug test fixtures of app are behind $ORDERS, which declares order ($FIXTURES_TASK compiles them). " +
                    "$ORDERS was not among the $MAX_SOURCES_BESIDE files read as source. Check again once they are compiled."
            )
    }

    @Test
    fun `defers analysis without errors for a package added to the same source set since the last build`() {
        val detekt = TypedDetekt(temporary, cli)
        val added = "app/src/main/kotlin/app/fresh/Fresh.kt"
        detekt.root.resolve(added).also { it.parent.createDirectories() }.writeText("package app.fresh\n\nclass Fresh\n")
        val main = Unbuilt("app", "debug classes", listOf(detekt.root.resolve("app/src/main/kotlin")), ":app:compileDebugKotlin", "")
        detekt.build.usual = detekt.compiled.copy(compiled = COMPILED, itself = Built(main, COMPILED, detekt.root))
        val unknown = CompileError(3, 12, "Unresolved reference 'fresh'.", "UNRESOLVED_REFERENCE")
        val unresolved = CompileError(5, 20, "Unresolved reference 'Fresh'.", "UNRESOLVED_REFERENCE")
        detekt.tools.reply = { request -> if (request.path.endsWith(added)) told() else erring(unknown, unresolved) }

        val verdict = detekt.run("package app\n\nimport app.fresh.Fresh\n\nfun newest(): Fresh = Fresh(SPANS, )\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note)
            .isEqualTo(
                "not analyzed yet: the debug classes of app are behind $added, which declares Fresh (:app:compileDebugKotlin compiles them). " +
                    "Read as source, $added did not give the compiler Fresh: the compiler knows a package from the classes it has of it, " +
                    "and has none of app.fresh. Check again once they are compiled."
            )
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler).isEmpty()
        assertThat(verdict.unbuilt.map { it.task }).containsExactly(":app:compileDebugKotlin")
    }

    @Test
    fun `defers a file's own error until the stale classes it references are rebuilt`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.fixtures()
        detekt.tools.reply = { request -> if (request.path.endsWith(ORDERS)) told() else erring(ORDER, MISMATCH) }

        val behind = detekt.run(ORDERED)
        detekt.fixtures(Long.MAX_VALUE)
        detekt.tools.reply = { erring(MISMATCH) }
        val compiled = detekt.run(ORDERED)

        assertThat(behind.note).isEqualTo(BEHIND_FIXTURES)
        assertThat(behind.errors).isEmpty()
        assertThat(behind.compiler).isEmpty()
        assertThat(compiled.note).isEqualTo("1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.")
        assertThat(compiled.unbuilt).isEmpty()
        assertThat(compiled.errors.map { it.rule }).containsExactly("RETURN_TYPE_MISMATCH")
    }

    @Test
    fun `rules out generation for a name in another source set and reports the error after compilation`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.fixtures(Long.MAX_VALUE)
        detekt.tools.reply = { erring(ORDER) }

        val verdict = detekt.run(ORDERED)

        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 4:5 Unresolved reference 'order'.")
        assertThat(verdict.unbuilt).isEmpty()
        assertThat(verdict.errors.map { it.message }).containsExactly("Unresolved reference 'order'.")
    }

    @Test
    fun `treats a name as possibly generated if no source set on the classpath declares it`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.fixtures()
        detekt.tools.reply = { erring(CompileError(4, 5, "Unresolved reference 'DaggerOrders'.", "UNRESOLVED_REFERENCE")) }

        val verdict = detekt.run("package app\n\nfun checks() {\n    DaggerOrders.create()\n}\n")

        val told =
            "No source file here declares DaggerOrders. The build generates sources for the debug classes of app: if DaggerOrders is one " +
                "it generates, :app:compileDebugKotlin makes it, and the file is checked again here once that has run."
        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 4:5 Unresolved reference 'DaggerOrders'. $told")
        assertThat(verdict.unbuilt).isEmpty()
        assertThat(verdict.errors.map { it.message }).containsExactly("Unresolved reference 'DaggerOrders'. $told")
    }

    @Test
    fun `reports an unresolved name as usual when only a different source set generates code`() {
        val detekt = TypedDetekt(temporary, cli)
        val tests = detekt.root.resolve("app/src/test/kotlin").createDirectories()
        val set = Unbuilt("app", "debug unit tests", listOf(tests), ":app:compileDebugUnitTestKotlin", "", true)
        detekt.build.usual = detekt.compiled.copy(generates = set)
        detekt.tools.reply = { erring(UNRESOLVED) }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 3:18 Unresolved reference 'Api'.")
        assertThat(verdict.errors.map { it.message }).containsExactly("Unresolved reference 'Api'.")
    }

    @Test
    fun `does not attribute compiler errors to the file if no lint model covers it`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.build.usual = detekt.compiled.copy(modeled = false)
        detekt.tools.reply = { erring(MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.")
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler.map { it.rule }).containsExactly("RETURN_TYPE_MISMATCH")
        assertThat(verdict.doubt).isEqualTo("what the file compiles against is not known for certain")
    }

    @Test
    fun `keeps parse errors without questioning whether the build will report them`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.build.usual = detekt.compiled.copy(modeled = false)
        detekt.tools.reply = { erring(CompileError(2, 1, "Expecting a top level declaration", CompileError.SYNTAX)) }

        val verdict = detekt.run()

        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler.map { "${it.line}:${it.column} ${it.rule}" }).containsExactly("2:1 SYNTAX")
        assertThat(verdict.doubt).isNull()
    }

    @Test
    fun `keeps unresolved references and flags pending code generation as a possible cause`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.build.differing = listOf("app/src/main/proto/api.proto")
        detekt.tools.reply = { erring(UNRESOLVED, MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler.map { it.rule }).containsExactly("UNRESOLVED_REFERENCE", "RETURN_TYPE_MISMATCH").inOrder()
        assertThat(verdict.doubt).isEqualTo("the build may have code yet to generate")
    }

    @Test
    fun `keeps compiler errors available on request and flags the missing unknown plugin as a possible cause`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply =
            { ToolReply(ToolOutcome.TOLD, UNLOADED, emptyList(), listOf(MISMATCH), null, true, listOf(UNLOADED_ERRORS), UNLOADED) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.; $UNLOADED")
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.compiler.map { it.rule }).containsExactly("RETURN_TYPE_MISMATCH")
        assertThat(verdict.doubt).isEqualTo("a compiler plugin of its compile task was not loaded")
    }

    @Test
    fun `missing plugins cast no doubt on syntax errors`() {
        val detekt = TypedDetekt(temporary, cli)
        val syntax = CompileError(2, 1, "Expecting a top level declaration", CompileError.SYNTAX)
        detekt.tools.reply =
            { ToolReply(ToolOutcome.TOLD, UNLOADED, emptyList(), listOf(syntax), null, true, listOf(UNLOADED_ERRORS), UNLOADED) }

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 2:1 Expecting a top level declaration")
        assertThat(verdict.errors.map { it.rule }).containsExactly("SYNTAX")
        assertThat(verdict.doubt).isNull()
    }

    @Test
    fun `accepts a file that compiles without an unknown plugin and marks that plugin's errors unchecked`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.tools.reply = { ToolReply(ToolOutcome.TOLD, UNLOADED, emptyList(), emptyList(), null, true, listOf(UNLOADED_ERRORS), UNLOADED) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note).isEqualTo(UNLOADED)
        assertThat(verdict.unchecked).isEqualTo(Unchecked("app", listOf(UNLOADED_ERRORS), null))
    }

    @Test
    fun `marks another variant missing an unknown plugin as unchecked and omits its errors from findings`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val doubted = ToolReply(ToolOutcome.TOLD, UNLOADED, emptyList(), listOf(UNRESOLVED), null, true, listOf(UNLOADED_ERRORS), UNLOADED)
        detekt.tools.reply = { request -> if (request.settings.errorsOnly) doubted else told() }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings).isEmpty()
        assertThat(verdict.note).isEqualTo("not checked for release: $UNLOADED")
        assertThat(verdict.unchecked?.rules).containsExactly("compiler errors for release")
    }

    @Test
    fun `detekt flags compiler errors as uncertain when compile dependencies were missing from the start`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.classes.deleteExisting()
        detekt.read()
        detekt.tools.reply = { erring(MISMATCH) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(verdict.note).isEqualTo("1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'.")
        assertThat(verdict.against).startsWith("${detekt.compiled.origin} debug, 0 of 0 boot and 0 of 1 entries there, stamp ")
        assertThat(verdict.errors).isEmpty()
        assertThat(verdict.doubt).isEqualTo("the classes it compiles against are missing or were changing")
    }

    @Test
    fun `gives no verdict for either variant if bytecode overrides source and the tool returns UNSURE`() {
        val copied = "the compiler read app/SteppedKt, a compiled copy of app/Stepped.kt, in place of the file"
        val unsure = ToolReply(ToolOutcome.UNSURE, copied, emptyList(), emptyList(), null, false)
        val usual = TypedDetekt(temporary.resolve("usual"), cli)
        usual.tools.reply = { unsure }
        val other = TypedDetekt(temporary.resolve("other"), cli)
        other.onlyForDebug()
        other.tools.reply = { request -> if (request.settings.errorsOnly) unsure else told() }

        val verdicts = listOf(usual.run(), other.run())

        assertThat(verdicts.map { it.outcome }).containsExactly(Outcome.FAILED, Outcome.FAILED)
        assertThat(verdicts.map { it.note }).containsExactly(copied, "for release, $copied").inOrder()
        assertThat(verdicts.flatMap { it.findings + it.errors + it.compiler }).isEmpty()
        assertThat(verdicts.map { it.unsettled }).containsExactly(false, false)
    }

    @Test
    fun `reports skipped checks and the reason even when the file has no findings`() {
        val detekt = TypedDetekt(temporary, cli)
        val copies = "findings that depend on a call resolving to a file its detekt task reads and not to the file's compiled copy"
        detekt.tools.reply =
            { ToolReply(ToolOutcome.TOLD, "the compiler is not known here", emptyList(), emptyList(), null, true, listOf(copies)) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note).isEqualTo("the compiler is not known here")
        assertThat(verdict.unchecked).isEqualTo(Unchecked("app", listOf(copies), null))
    }

    @Test
    fun `skips compilation and marks the other variant unchecked when classpath entries are missing`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(detekt.root.resolve("app/build/unbuilt"))))
        detekt.tools.reply = { request -> if (request.settings.errorsOnly) erring(UNRESOLVED) else told() }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings).isEmpty()
        assertThat(verdict.note).isEqualTo("not checked for release: app/build/unbuilt is not built here")
        assertThat(verdict.unchecked).isEqualTo(Unchecked("app", listOf("compiler errors for release"), ":app:compileReleaseKotlin"))
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false)
    }

    @Test
    fun `marks the other variant unchecked and names the build task for its first unbuilt source set`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val main = Unbuilt("app", "release classes", emptyList(), ":app:compileReleaseKotlin", "")
        detekt.build.variants = mapOf("release" to detekt.compiled.release(emptyList()).copy(unbuilt = listOf(main)))

        val verdict = detekt.run()

        assertThat(verdict.note)
            .isEqualTo("not checked for release: the release classes of app are not built here (:app:compileReleaseKotlin builds them)")
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false)
    }

    @Test
    fun `marks the other variant unchecked when a module source is newer than its classes`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val written = detekt.root.resolve("app/src/main/kotlin/app").createDirectories().resolve("Later.kt")
        written.writeText("package app\n")
        detekt.build.variants = mapOf("release" to detekt.compiled.release(emptyList()).copy(compiled = 1))

        val verdict = detekt.run()

        assertThat(verdict.note)
            .isEqualTo("not checked for release: its classes were compiled before app/src/main/kotlin/app/Later.kt was written")
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false)
    }

    @Test
    fun `checks the other variant if dependency classes are newer than all inputs regardless of local edits`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.build.differing = listOf(detekt.used())
        val lib = Built(detekt.lib, Long.MAX_VALUE, detekt.root, listOf(detekt.root.resolve("lib/src/main")))
        detekt.build.variants = mapOf("release" to detekt.compiled.release(emptyList()).copy(uses = listOf("lib"), built = listOf(lib)))
        detekt.tools.reply = { request -> if (request.settings.errorsOnly) erring(UNRESOLVED) else told() }

        val verdict = detekt.run()

        assertThat(verdict.note).isNull()
        assertThat(verdict.findings.map { it.message }).containsExactly("does not compile for release: Unresolved reference 'Api'.")
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false, true).inOrder()
    }

    @Test
    fun `skips the other variant if even an unchanged source is newer than its dependency's classes`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val written = Files.getLastModifiedTime(detekt.root.resolve(detekt.used())).toMillis()
        val lib = Built(detekt.lib, written + 1, detekt.root, listOf(detekt.root.resolve("lib/src/main")), written)
        detekt.build.variants = mapOf("release" to detekt.compiled.release(emptyList()).copy(uses = listOf("lib"), built = listOf(lib)))

        val verdict = detekt.run()

        assertThat(verdict.note)
            .isEqualTo("not checked for release: the classes of lib were compiled before lib/src/main/res/values/strings.xml was written")
        assertThat(verdict.unchecked).isEqualTo(Unchecked("app", listOf("compiler errors for release"), ":app:compileReleaseKotlin"))
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false)
    }

    @Test
    fun `checks another variant even when its classpath has no classes from a module it uses`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.build.variants = mapOf("release" to detekt.compiled.release(emptyList()).copy(uses = listOf("lib"), built = emptyList()))

        val verdict = detekt.run()

        assertThat(verdict.note.orEmpty()).doesNotContain("not checked for release")
        assertThat(verdict.unchecked).isNull()
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).contains(true)
    }

    @Test
    fun `skips the other variant if dependency inputs or build times are unknown`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val release = detekt.compiled.release(emptyList()).copy(uses = listOf("lib"))
        val untimed = "cannot tell whether the classes of lib are behind their sources, as nothing says when they were compiled"
        val notes =
            listOf(release.copy(built = listOf(Built(detekt.lib, Long.MAX_VALUE, detekt.root))), release.copy(unsure = listOf(untimed))).map {
                detekt.build.variants = mapOf("release" to it)
                detekt.run().note
            }
        detekt.build.variants = mapOf("release" to release.copy(uses = emptyList(), inputs = null))
        val unread = detekt.run().note
        detekt.build.variants = mapOf("release" to release.copy(uses = emptyList(), compiled = 0))

        assertThat(notes)
            .containsExactly(
                "not checked for release: no sync read what the classes of lib are compiled from",
                "not checked for release: $untimed",
            )
            .inOrder()
        assertThat(unread).isEqualTo("not checked for release: no sync read what compileReleaseKotlin compiles")
        assertThat(detekt.run().note).isEqualTo("not checked for release: nothing says when its classes were compiled")
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false, false, false, false)
    }

    @Test
    fun `scans each class source directory once per turn end across files and repeated plans`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.used()
        detekt.root.resolve("app/src/main/kotlin/app").createDirectories()
        val files = (1..3).map { "app/src/main/kotlin/app/Planned$it.kt" }
        files.forEach { detekt.root.resolve(it).writeText(CONTENT) }
        val lib = Built(detekt.lib, Long.MAX_VALUE, detekt.root, listOf(detekt.root.resolve("lib/src/main")))
        detekt.build.usual = detekt.compiled.copy(uses = listOf("lib"), built = listOf(lib))
        detekt.build.variants = mapOf("release" to detekt.compiled.release(emptyList()).copy(uses = listOf("lib"), built = listOf(lib)))
        val plans = { files.flatMap { file -> List(2) { (detekt.analyzer.plan(detekt.engine.target(file, CONTENT)) as Plan.Run).fingerprint } } }

        val (walked, first) = SPANS.open().use { span -> span.during { plans() }.let { span.counted(WALKED) to it } }
        val (again, second) = SPANS.open().use { span -> span.during { plans() }.let { span.counted(WALKED) to it } }

        val made = detekt.compiled.sources.size + 1
        assertThat(listOf(walked, again)).containsExactly(made, made)
        assertThat(second).isEqualTo(first)
    }

    @Test
    fun `rereads a module's classpath once per turn end across files that skip another variant`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.root.resolve("app/src/main/kotlin/app").createDirectories().resolve("Later.kt").writeText("package app\n")
        detekt.build.variants = mapOf("release" to detekt.compiled.release(emptyList()).copy(compiled = 1))
        val files = (1..3).map { "app/src/main/kotlin/app/Planned$it.kt" }
        val plans = { files.flatMap { file -> List(2) { (detekt.analyzer.plan(detekt.engine.target(file, CONTENT)) as Plan.Run).fingerprint } } }

        val (reread, first) = SPANS.open().use { span -> span.during { plans() }.let { span.counted(REREAD) to it } }
        val (again, second) = SPANS.open().use { span -> span.during { plans() }.let { span.counted(REREAD) to it } }

        assertThat(listOf(reread, again)).containsExactly(1, 1)
        assertThat(second).isEqualTo(first)
    }

    @Test
    fun `checks the other variant even if the file is newer than its module's classes`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.root.resolve(SOURCE).also { it.parent.createDirectories() }.writeText(CONTENT)
        detekt.build.variants = mapOf("release" to detekt.compiled.release(emptyList()).copy(compiled = 1))

        val verdict = detekt.run()

        assertThat(verdict.note).isNull()
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false, true).inOrder()
    }

    @Test
    fun `skips variants from the lint model when sync read no classpath for the file's compile task`() {
        val detekt = TypedDetekt(temporary, UNTASKED_APP.format(cli))
        detekt.build.usual = detekt.compiled.copy(task = null)

        val verdict = detekt.run()

        assertThat(verdict.note).isEqualTo("not checked for release: the sync read no classpath of the file's compile task")
        assertThat(verdict.unchecked).isEqualTo(Unchecked("app", listOf("compiler errors for release"), null))
    }

    @Test
    fun `explains why other variants were skipped when sync could not read the compile classpath`() {
        val unread = """"sources": {"compileDebugKotlin": ["app/src/main/kotlin"]}, "unread": {"compileDebugKotlin": "the sync ran online"},"""
        val detekt = TypedDetekt(temporary, UNTASKED_APP.format(cli).replace(""""sections":""", """$unread "sections":"""))
        detekt.build.usual = detekt.compiled.copy(task = null)

        val verdict = detekt.run()

        assertThat(verdict.note)
            .isEqualTo("not checked for release: the sync could not read what compileDebugKotlin compiles against: the sync ran online")
    }

    @Test
    fun `retries when a compile jar disappears between classpath reads during a possible rebuild`() {
        val detekt = TypedDetekt(temporary, JARRED_APP.format(cli))
        detekt.build.usual = null
        val jar = detekt.root.resolve(JAR).also { it.parent.createDirectories() }
        jar.writeText("")
        val target = detekt.engine.target(SOURCE, CONTENT)

        val built = detekt.analyzer.plan(target)
        jar.deleteExisting()
        val gone = detekt.analyzer.plan(target)
        val after = detekt.analyzer.plan(target)

        assertThat(built).isInstanceOf(Plan.Run::class.java)
        val verdict = (gone as Plan.Run).body()
        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.unsettled).isTrue()
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.watch).isEqualTo(jar)
        assertThat(verdict.against).isEqualTo("$JAR is gone, which was there when what the file compiles against was last read")
        assertThat((after as Plan.Skip).reason).isEqualTo(UNBUILT_JAR)
    }

    @Test
    fun `retries after Gradle finishes if a compile jar is missing during the build`() {
        val detekt = TypedDetekt(temporary, JARRED_APP.format(cli))
        detekt.build.usual = null
        val target = detekt.engine.target(SOURCE, CONTENT)
        val lock = detekt.root.resolve(".gradle/buildOutputCleanup").createDirectories().resolve("buildOutputCleanup.lock")

        val idle = detekt.analyzer.plan(target)
        lock.writeBytes(heldLock(ProcessHandle.current().pid().toString()))
        val during = detekt.analyzer.plan(target)
        val again = detekt.analyzer.plan(target)
        lock.writeBytes(heldLock("").copyOf(LOCK_STATE))
        val ended = detekt.analyzer.plan(target)

        assertThat((idle as Plan.Skip).reason).isEqualTo(UNBUILT_JAR)
        val verdict = (during as Plan.Run).body()
        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.unsettled).isTrue()
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.watch).isEqualTo(detekt.root.resolve(JAR))
        assertThat(verdict.against).isEqualTo("$JAR is not there, and a Gradle build is running in the checkout")
        assertThat(again).isInstanceOf(Plan.Run::class.java)
        assertThat((ended as Plan.Skip).reason).isEqualTo(UNBUILT_JAR)
    }

    @Test
    fun `uses the compile classpath paired with the build's detekt task in a flavored module`() {
        val detekt = TypedDetekt(temporary, flavored(cli, listOf("HarborDebug", "MeadowDebug")))
        detekt.build.usual = null
        val jar = detekt.root.resolve(resourceClass("HarborDebug")).also { it.parent.createDirectories() }
        jar.writeText("")
        detekt.still()

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note).isNull()
        assertThat(detekt.tools.requests.single().settings.classpath).containsExactly(jar.toString())
    }

    @Test
    fun `reports using the next built variant when the first detekt variant is unbuilt`() {
        val detekt = TypedDetekt(temporary, flavored(cli, FLAVORED))
        detekt.build.usual = null
        val jar = detekt.root.resolve(resourceClass("HarborDebug")).also { it.parent.createDirectories() }
        jar.writeText("")
        val target = detekt.engine.target(SOURCE, CONTENT)
        detekt.still()

        val verdict = (detekt.analyzer.plan(target) as Plan.Run).body()
        jar.deleteExisting()
        val unbuilt = detekt.analyzer.plan(target)

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note)
            .isEqualTo(
                "checked as :app:detektHarborDebug does: what :app:detektHarborAudit checks it against is not built here: " +
                    "app/build/r/harborAudit/R.jar, which app/src/main compiles against " +
                    "(:app:compileHarborAuditKotlin builds what it compiles against)"
            )
        assertThat(detekt.tools.requests.single().settings.classpath).containsExactly(jar.toString())
        assertThat((unbuilt as Plan.Skip).reason)
            .isEqualTo(
                "not built here: app/build/r/harborAudit/R.jar, which app/src/main compiles against " +
                    "(:app:compileHarborAuditKotlin builds what it compiles against)"
            )
    }

    @Test
    fun `never substitutes another variant's classpath when sync missed the linked compile task's classpath`() {
        val app = flavored(cli, listOf("HarborDebug")).replace(""""compileHarborDebugKotlin": ["app/build/r/harborDebug/R.jar"], """, "")
        val detekt = TypedDetekt(temporary, app)
        detekt.build.usual = null

        val plan = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT))

        assertThat((plan as Plan.Skip).reason).isEqualTo("app does not run Android lint, whose model is where a classpath comes from")
    }

    @Test
    fun `classpath shows the selected compile task, entries and variant fallback for a flavored module`() {
        val detekt = TypedDetekt(temporary, flavored(cli, FLAVORED))
        detekt.build.usual = null
        val jar = detekt.root.resolve(resourceClass("HarborDebug")).also { it.parent.createDirectories() }
        jar.writeText("")
        val source = detekt.root.resolve(SOURCE).also { it.parent.createDirectories() }
        val compiled = Compiled(Worktrees(SPANS, Unwatched, USER_HOME), detekt.engine.wirings, detekt.engine.host, listOf(detekt.analyzer))

        val said = compiled.print(source, lint = false).lines()

        assertThat(said).containsAtLeast("  task compileHarborDebugKotlin", "  entry $jar").inOrder()
        assertThat(said)
            .contains(
                "  stands checked as :app:detektHarborDebug does: what :app:detektHarborAudit checks it against is not built here: " +
                    "app/build/r/harborAudit/R.jar, which app/src/main compiles against " +
                    "(:app:compileHarborAuditKotlin builds what it compiles against)"
            )
    }

    @Test
    fun `reports unknown type resolution inputs when sync cannot match a detekt task to a compile task`() {
        val unknown = "no Kotlin compile task of the project compiles against what it resolves types against"
        val app = flavored(cli, listOf("HarborDebug")).replace(""""compile": "compileHarborDebugKotlin"""", """"unknown": "$unknown"""")
        val detekt = TypedDetekt(temporary, app)
        detekt.build.usual = null
        detekt.root.resolve(resourceClass("HarborAudit")).also { it.parent.createDirectories() }.writeText("")

        val plan = detekt.analyzer.plan(detekt.engine.target(SOURCE, CONTENT))

        assertThat((plan as Plan.Skip).reason).isEqualTo("what :app:detektHarborDebug resolves types against is not known: $unknown")
    }

    @Test
    fun `reports using the next built variant when the first detekt task has no known compile task`() {
        val unknown = "compileHarborAuditKotlin and compileHarborDebugKotlin all compile against what it resolves types against"
        val app = flavored(cli, FLAVORED).replace(""""compile": "compileHarborAuditKotlin"""", """"unknown": "$unknown"""")
        val detekt = TypedDetekt(temporary, app)
        detekt.build.usual = null
        detekt.root.resolve(resourceClass("HarborDebug")).also { it.parent.createDirectories() }.writeText("")
        detekt.still()

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.note)
            .isEqualTo("checked as :app:detektHarborDebug does: what :app:detektHarborAudit resolves types against is not known: $unknown")
    }

    @Test
    fun `names the skipped detekt task when checking another variant even on compiler errors`() {
        val detekt = TypedDetekt(temporary, flavored(cli, FLAVORED))
        detekt.build.usual = null
        detekt.root.resolve(resourceClass("HarborDebug")).also { it.parent.createDirectories() }.writeText("")
        val stands =
            "checked as :app:detektHarborDebug does: what :app:detektHarborAudit checks it against is not built here: " +
                "app/build/r/harborAudit/R.jar, which app/src/main compiles against " +
                "(:app:compileHarborAuditKotlin builds what it compiles against)"
        val left = Unchecked("app", listOf("what :app:detektHarborAudit finds against the classes of its own variant"), ":app:detektHarborAudit")
        detekt.still()

        val inOrder = detekt.run()
        detekt.tools.reply = { erring(MISMATCH) }
        val erring = detekt.run()

        assertThat(inOrder.note).isEqualTo(stands)
        assertThat(inOrder.unchecked).isEqualTo(left)
        assertThat(erring.outcome).isEqualTo(Outcome.DEGRADED)
        assertThat(erring.note).startsWith("$stands; 1 compiler errors, first at ")
        assertThat(erring.unchecked).isEqualTo(left)
        assertThat(erring.compiler).hasSize(1)
    }

    @Test
    fun `reports compile errors when another built variant's synced task lacks a referenced symbol`() {
        val library = temporary.resolve("library").createDirectories().toRealPath()
        library.resolve("lib").createDirectories().resolve("Api.class").writeText("")
        val engine = SyncedEngine(temporary, ROOT_PROJECT, TASKED_APP.format(cli, library))
        val release = engine.synced.worktree.root.resolve("app/build/out/release")
        release.resolve("app").createDirectories().resolve("B.class").writeText("")
        val marker = release.resolve("META-INF").createDirectories().resolve("app.kotlin_module").also { it.writeText("") }
        Files.setLastModifiedTime(marker, FileTime.from(Instant.now().plusSeconds(60)))
        val tools = ScriptedTools<DetektSettings>(kept = 2)
        val analyzer = DetektAnalyzer(true, SteeredHost(engine.host, SteeredBuild(engine.host.build), tools), tools)
        tools.reply = { request -> if (request.settings.errorsOnly) erring(UNRESOLVED) else told() }
        engine.ahead = Duration.ofMinutes(5)

        val verdict = (analyzer.plan(engine.target(SOURCE, CONTENT)) as Plan.Run).body()

        assertThat(verdict.findings.map { "${it.analyzer} ${it.rule} ${it.line}: ${it.message}" })
            .containsExactly("kotlin UNRESOLVED_REFERENCE 3: does not compile for release: Unresolved reference 'Api'.")
        assertThat(verdict.note)
            .isEqualTo("not checked for preview: the preview classes of app are not built here (:app:compilePreviewKotlin builds them)")
        assertThat(tools.requests.filter { it.settings.errorsOnly }).hasSize(1)
    }

    @Test
    fun `reports another variant's errors as findings if the file compiles for the default variant`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        val finding = ToolFinding("MagicNumber", "This is a magic number.", SOURCE, 3, 30, "Error")
        detekt.tools.reply = { request -> if (request.settings.errorsOnly) erring(UNRESOLVED) else told(listOf(finding)) }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { "${it.analyzer} ${it.rule} ${it.line}: ${it.message}" })
            .containsExactly(
                "kotlin UNRESOLVED_REFERENCE 3: does not compile for release: Unresolved reference 'Api'.",
                "detekt-tr MagicNumber 3: This is a magic number.",
            )
            .inOrder()
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false, true).inOrder()
    }

    @Test
    fun `omits another variant's errors if a build rewrites its classpath during analysis`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.tools.reply = { request ->
            if (request.settings.errorsOnly) {
                detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(detekt.classes)))
                erring(UNRESOLVED)
            } else {
                told()
            }
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings).isEmpty()
    }

    @Test
    fun `suggests rechecking if the tool fails on another variant after a build rewrites its classpath`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.tools.reply = { request ->
            if (request.settings.errorsOnly) {
                detekt.build.variants = mapOf("release" to detekt.compiled.release(listOf(detekt.classes)))
                error("a class changed while it was read")
            }
            told()
        }

        val verdict = detekt.run()

        assertThat(verdict.outcome).isEqualTo(Outcome.FAILED)
        assertThat(verdict.note).isEqualTo(REBUILDING)
        assertThat(verdict.unsettled).isTrue()
    }

    @Test
    fun `fails with the tool's exception if another variant's classpath has not changed since planning`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()
        detekt.tools.reply = { request -> if (request.settings.errorsOnly) error("detekt broke") else told() }

        val failure = assertThrows<IllegalStateException> { detekt.run() }

        assertThat(failure).hasMessageThat().isEqualTo("detekt broke")
    }

    @Test
    fun `compiles only the default variant if the file uses no dependencies unique to it`() {
        val detekt = TypedDetekt(temporary, cli)
        detekt.onlyForDebug()

        val verdict = detekt.run("package app\n\nfun two(): Int = 2\n")

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(detekt.tools.requests.map { it.settings.errorsOnly }).containsExactly(false)
    }

    @Test
    fun `passes detekt the source compile task's classpath and the file's baseline entries`() {
        val plugin = fetched.resolve("parcelize.jar").also { it.writeText("") }
        val gone = fetched.resolve("gone.jar")
        val compiling = { jar: Path -> TYPED_APP.format(cli).replace(""""sources":""", COMPILING.format(jar) + """"sources":""") }
        val detekt = TypedDetekt(temporary.resolve("detekt"), compiling(plugin))
        val lacking = TypedDetekt(temporary.resolve("lacking"), compiling(gone))
        detekt.root.resolve("app/detekt-baseline.xml").writeText(BASELINE)

        val verdicts = listOf(detekt.run(), lacking.run())

        val settings = detekt.tools.requests.single().settings
        val compiler = settings.compiler
        val slice = Path.of(checkNotNull(settings.baseline)).readText()
        assertThat(verdicts.map { it.outcome }).containsExactly(Outcome.OK, Outcome.OK)
        assertThat(compiler.languageVersion to compiler.apiVersion).isEqualTo("2.3" to "2.2")
        assertThat(compiler.arguments)
            .containsExactly("-Xcontext-parameters", "-opt-in", "kotlin.RequiresOptIn", "-Xexplicit-api=strict")
            .inOrder()
        assertThat(compiler.plugins).containsExactly(plugin.toString())
        assertThat(compiler.pluginOptions).containsExactly("plugin:parcelize:out=${detekt.root}/app/build")
        assertThat(compiler.pluginsWhole).isTrue()
        assertThat(lacking.tools.requests.single().settings.compiler.pluginsWhole).isFalse()
        assertThat(slice).contains("<ID>MagicNumber:A.kt:$7</ID>")
        assertThat(slice).doesNotContain("B.kt")
        assertThat(lacking.tools.requests.single().settings.baseline).isNull()
    }

    @Test
    fun `the analyzer counts, trims and releases compiler sessions created by the tool`() {
        val detekt = TypedDetekt(temporary, cli)

        val before = detekt.analyzer.release(listOf("unused"))
        detekt.run()
        detekt.analyzer.trim(Duration.ofMinutes(5))
        val closed = detekt.analyzer.release(listOf("one", "two"))

        assertThat(before).isEqualTo(0)
        assertThat(detekt.tools.trimmed).containsExactly(Duration.ofMinutes(5))
        assertThat(closed).isEqualTo(2)
        assertThat(detekt.tools.released).containsExactly(listOf("one", "two"))
        assertThat(detekt.analyzer.kept()).isEqualTo("2 sessions")
    }

    @Test
    fun `reports errors immediately when the changed fixture and file have compatible compile tasks`() {
        val detekt = fixtured(temporary, cli, """"app/build/generated/ksp/classes"""")
        detekt.changedFixtures()
        detekt.tools.reply = { apart(emptyList()) }

        val beside = detekt.run(ORDERED)
        detekt.tools.reply = { erring(MISMATCH, UNRESOLVED.copy(line = 9)) }
        val both = detekt.run("$ORDERED\n")
        detekt.tools.reply = { told() }
        val compiling = detekt.run("$ORDERED\n\n")

        assertThat(listOf(beside.outcome, beside.note)).containsExactly(Outcome.DEGRADED, ERRORS_BESIDE).inOrder()
        assertThat(beside.errors.map { "${it.analyzer} ${it.rule} ${it.line}" })
            .containsExactly("kotlin RETURN_TYPE_MISMATCH 5", "kotlin UNRESOLVED_REFERENCE 9")
            .inOrder()
        assertThat(beside.unbuilt).isEmpty()
        assertThat(listOf(both.outcome, both.note)).containsExactly(Outcome.DEGRADED, ERRORS_BESIDE).inOrder()
        assertThat(listOf(compiling.outcome, compiling.note)).containsExactly(Outcome.OK, null).inOrder()
        assertThat(
            detekt.tools.requests.map {
                it.settings.withheld.joinToString()
            }
        ).containsExactly(ORDERS_CLASSES, ORDERS_CLASSES, ORDERS_CLASSES)
        assertThat(
            detekt.tools.requests.map { request ->
                request.settings.beside.map { it.relPath }
            }.distinct()
        ).containsExactly(listOf(ORDERS))
    }

    @Test
    fun `defers errors when a changed fixture has an incompatible compile task`() {
        val library = fetched.resolve("clock.jar").also { it.writeText("") }
        val held = { detekt: TypedDetekt, friend: Boolean ->
            detekt.changedFixtures(friend)
            detekt.tools.reply = { apart(emptyList()) }
            detekt.run(ORDERED).note to detekt.tools.requests.flatMap { it.settings.withheld }
        }

        val unlike =
            listOf(
                held(fixtured(temporary.resolve("language"), cli, compiler = """"languageVersion": "2.1""""), true),
                held(fixtured(temporary.resolve("unable"), cli, compiler = """"unable": "no plugins""""), true),
                held(fixtured(temporary.resolve("against"), cli, against = """"$library""""), true),
                held(fixtured(temporary.resolve("generates"), cli, generates = """"kaptDebugKotlin""""), true),
                held(fixtured(temporary.resolve("friendless"), cli), false),
                held(TypedDetekt(temporary.resolve("typed"), cli), true),
            )

        assertThat(unlike.distinct()).containsExactly(HELD_FOR_FIXTURES to emptyList<String>())
    }

    @Test
    fun `defers analysis if the file might use a changed fixture implicitly`() {
        val held = { name: String, content: String, prepare: (TypedDetekt) -> Unit ->
            val detekt = fixtured(temporary.resolve(name), cli)
            detekt.changedFixtures()
            prepare(detekt)
            detekt.tools.reply = { apart(emptyList()) }
            detekt.run(content).note to detekt.tools.requests.flatMap { it.settings.withheld }
        }
        val generated = "app/build/generated/ksp/debugTestFixtures/kotlin/app/Made.kt"
        val sources = { detekt: TypedDetekt -> detekt.root.resolve(FIXTURES_SOURCES) }
        val withGenerated = { detekt: TypedDetekt ->
            val built = checkNotNull(detekt.build.usual).built.single()
            val made = detekt.root.resolve("app/build/generated/ksp/debugTestFixtures/kotlin")
            detekt.build.usual = checkNotNull(detekt.build.usual).copy(built = listOf(built.copy(inputs = listOf(sources(detekt), made))))
        }

        val unsure =
            listOf(
                held("operator", ORDERED) { it.root.resolve(ORDERS).writeText("$ORDERING\noperator fun OrderPage.not() = this\n") },
                held("redeclared", "$ORDERED\nclass OrderPage\n") {},
                held("generated", ORDERED) {
                    it.unchangedFixture(generated, "package app\n\nfun made() = OrderPage()\n")
                    withGenerated(it)
                },
                held("java", ORDERED) {
                    val java = sources(it).resolve("app/Late.java")
                    java.writeText("package app;\n\nclass Late {}\n")
                },
                held("many", ORDERED) { detekt ->
                    repeat(MAX_SOURCES_BESIDE) {
                        detekt.unchangedFixture("$FIXTURES_SOURCES/app/Page$it.kt", "package app\n\nfun page$it() = OrderPage()\n")
                    }
                },
            )

        assertThat(unsure.distinct()).containsExactly(HELD_FOR_FIXTURES to emptyList<String>())
    }

    @Test
    fun `defers errors that the build might not reproduce`() {
        val detekt = fixtured(temporary, cli)
        detekt.changedFixtures()
        val redeclared = CompileError(3, 1, "Conflicting overloads: fun checks(): Unit", "CONFLICTING_OVERLOADS")
        val unloaded =
            ToolReply(ToolOutcome.TOLD, null, emptyList(), emptyList(), null, true, listOf(UNLOADED_ERRORS), UNLOADED, listOf(MISMATCH))

        detekt.tools.reply = { ToolReply(ToolOutcome.TOLD, null, emptyList(), emptyList(), null, true, emptyList(), null, listOf(redeclared)) }
        val merged = detekt.run(ORDERED)
        detekt.tools.reply = { unloaded }
        val doubted = detekt.run("$ORDERED\n")
        detekt.tools.reply = { ToolReply(ToolOutcome.TOLD, null, emptyList(), listOf(MISMATCH), null, true, listOf(UNLOADED_ERRORS), UNLOADED) }
        val erring = detekt.run("$ORDERED\n\n")

        assertThat(merged.note).contains("Read as source, $ORDERS gives the file 1 compiler errors that it does not have against those classes")
        assertThat(doubted.note).contains("Read as source, $ORDERS gives the file 1 compiler errors that it does not have against those classes")
        assertThat(erring.note)
            .endsWith(
                "1 files were written since the classes the file compiles against were compiled: kept from their classes and read beside " +
                    "1 of them as source, the file has 1 compiler errors, first at 5:1 Return type mismatch: expected 'Int'. " +
                    "Check again once they are compiled."
            )
        assertThat(merged.errors + doubted.errors + erring.errors).isEmpty()
    }

    @Test
    fun `loads source and hides classes for an unchanged fixture that uses a changed name`() {
        val detekt = fixtured(temporary, cli)
        detekt.changedFixtures()
        val carts = "$FIXTURES_SOURCES/app/Carts.kt"
        detekt.unchangedFixture(carts, "package app\n\nfun cart() = OrderPage()\n")
        detekt.unchangedFixture("$FIXTURES_SOURCES/app/Clocks.kt", "package app\n\nfun clock() = 0L\n")
        detekt.tools.reply = { apart(emptyList()) }

        val verdict = detekt.run(ORDERED)

        val request = detekt.tools.requests.single()
        assertThat(verdict.note).isEqualTo(ERRORS_BESIDE)
        assertThat(request.settings.beside.map { it.relPath }).containsExactly(carts, ORDERS).inOrder()
        assertThat(
            request.settings.withheld.joinToString()
        ).isEqualTo("app/CartsKt, app/OrderPage, app/OrdersKt, app/cart, app/order, app/seeTotal")
    }

    @Test
    fun `allows an extra resource jar for fixtures unless a changed fixture uses R`() {
        val resources = """"app/build/R.jar""""
        val note = { name: String, naming: String ->
            val detekt = fixtured(temporary.resolve(name), cli, resources)
            detekt.root.resolve("app/build").createDirectories().resolve("R.jar").writeText("")
            detekt.changedFixtures()
            detekt.root.resolve(ORDERS).writeText(ORDERING + naming)
            detekt.tools.reply = { apart(emptyList()) }
            detekt.run(ORDERED).note
        }

        assertThat(listOf(note("plain", ""), note("titled", "\nfun title() = R.string.title\n")))
            .containsExactly(ERRORS_BESIDE, HELD_FOR_FIXTURES)
            .inOrder()
    }

    @Test
    fun `keeps the result from compiled classes if the extra source is no newer than the classes`() {
        val detekt = TypedDetekt(temporary, cli)
        val beside = "app/src/debug/kotlin/app/Beside.kt"
        val read = detekt.root.resolve(beside).also { it.parent.createDirectories() }
        read.writeText("package app\n\nobject Beside\n")
        Files.setLastModifiedTime(read, FileTime.fromMillis(COMPILED - 60_000))
        detekt.build.usual = detekt.compiled.copy(sources = detekt.compiled.sources + listOf(detekt.root.resolve("app/src/debug/kotlin")))
        val finding = ToolFinding("MagicNumber", "This is a magic number.", SOURCE, 5, 30, "Error")
        detekt.tools.reply = { apart(listOf(finding)) }

        val verdict = detekt.run("package app\n\nimport app.Beside\n\nfun two(): Int = Beside.hashCode()\n")

        assertThat(detekt.tools.requests.single().settings.beside.map { it.relPath }).containsExactly(beside)
        assertThat(listOf(verdict.outcome, verdict.note)).containsExactly(Outcome.OK, null).inOrder()
        assertThat(verdict.findings.map { it.rule }).containsExactly("MagicNumber")
    }

    @Test
    fun `reports errors when the same compile task includes a changed file outside the detekt task`() {
        val detekt = fixtured(temporary, cli)
        val sources = detekt.root.resolve("app/src/debug/kotlin")
        val beside = "app/src/debug/kotlin/app/Beside.kt"
        detekt.root.resolve(beside).also { it.parent.createDirectories() }.writeText("package app\n\nfun beside(): Long = 2\n")
        val set = Unbuilt("app", "debug classes", listOf(sources), ":app:compileDebugKotlin", "")
        val itself = Built(set, COMPILED, detekt.root, listOf(sources))
        detekt.build.usual = detekt.compiled.copy(sources = detekt.compiled.sources + listOf(sources), compiled = COMPILED, itself = itself)
        detekt.tools.reply = { apart(emptyList()) }

        val verdict = detekt.run("package app\n\nfun two(): Int = beside()\n")

        assertThat(verdict.note).isEqualTo(ERRORS_BESIDE)
        assertThat(detekt.tools.requests.single().settings.withheld).containsExactly("app/BesideKt", "app/beside").inOrder()
    }
}
