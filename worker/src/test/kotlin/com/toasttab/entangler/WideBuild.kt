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

import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.detekt.DetektAnalyzer
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.lint.LintAnalyzer
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.spotless.SpotlessAnalyzer
import com.toasttab.entangler.engine.AnalyzerHost
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

internal const val WIDE_RATCHET = "base"

internal const val WIDE_COMPILED = 1_700_000_000_000L

internal class WideBuild(
    directory: Path,
    jars: Int,
    modules: Int,
    files: Int,
    private val moduleFiles: Int = MODULE_FILES,
    fresh: Duration = Duration.ZERO,
    classpaths: Duration = fresh,
    refresher: Executor = Executor(Runnable::run),
    also: List<String> = emptyList(),
    apart: List<String> = emptyList(),
    lenders: List<String> = emptyList(),
    unbuilt: List<String> = emptyList(),
    release: List<String>? = null,
    variants: String? = null,
) {
    val synced = SyncedRepository(directory)
    val root: Path = synced.main
    val host: AnalyzerHost
    val detektTools = ScriptedTools<DetektSettings>(kept = 1)
    val lintTools = ScriptedTools<LintSettings>(kept = 1)
    val detekt: DetektAnalyzer

    val detektBuild: SteeredBuild
    val lint: LintAnalyzer

    val spotless: SpotlessAnalyzer

    val looks = AtomicInteger()

    lateinit var wirings: Wirings
        private set

    var ahead: Duration = Duration.ofMinutes(1)

    val sources: List<String> = (1..files).map { "app/src/main/kotlin/app/File$it.kt" }

    private val fetched: Path = synced.base.resolve("fetched").createDirectories()
    private val used = (1..modules).map { "lib$it" }

    init {
        val tool = old(fetched.resolve("detekt-cli-2.0.0.jar"), "")
        val lintJar = old(fetched.resolve("lint-gradle-32.5.1.jar"), "")
        val libraries = (1..jars).map { jarOf(fetched.resolve("library$it.jar"), "library $it").also(::aged) }
        used.forEach { module ->
            old(root.resolve("$module/build.gradle"), "// $module\n")
            old(root.resolve("$module/build/classes/kotlin/main/META-INF/$module.kotlin_module"), "")
            (1..moduleFiles).forEach { index ->
                old(root.resolve("$module/build/classes/kotlin/main/$module/Api$index.class"), "class")
                source(root.resolve("$module/src/main/kotlin/$module/Api$index.kt"), "package $module\n\nclass Api$index\n")
            }
        }
        old(root.resolve("app/build/out/debug/META-INF/app.kotlin_module"), "")
        sources.forEachIndexed { index, source ->
            old(root.resolve("app/build/out/debug/app/File${index + 1}.class"), "class")
            source(root.resolve(source), content(index + 1))
        }
        model(libraries)
        val classpath = libraries.map { "\"$it\"" } + used.map { "\"$it/build/classes/kotlin/main\"" } + also.map { "\"$it\"" }
        val compiles = listOfNotNull("compileDebugKotlin", release?.let { "compileReleaseKotlin" })
        val other = release?.let { paths -> """, "compileReleaseKotlin": [${paths.joinToString(", ") { "\"$it\"" }}]""" }.orEmpty()
        val outputs =
            compiles.joinToString(", ") {
                "\"$it\": \"app/build/out/${it.removePrefix("compile").removeSuffix("Kotlin").lowercase()}\""
            }
        if (release != null) {
            old(root.resolve("app/build/out/release/META-INF/app.kotlin_module"), "")
            old(root.resolve("app/build/out/release/app/File1.class"), "class")
        }
        val compile =
            listOfNotNull(
                """"models": ["app/build/model/debug"]""",
                """"libraries": {"main": [${lenders.joinToString(", ") { "\"fixtures::$it\"" }}]}""".takeIf { lenders.isNotEmpty() },
                variants?.let { """"apart": $it""" },
            )
        val reported = root.resolve("reported").createDirectories()
        reported.resolve("%.json").writeText(
            """{"path": ":", "dir": "", "script": "build.gradle", "sections": {"spotless": {"lib": ["lib.jar"], "formats": [$RATCHETED]}}}"""
        )
        reported.resolve("shared/spotless").createDirectories().resolve("held.json").writeText(NO_STEP_FILES)
        reported.resolve("%app.json").writeText(
            """{"path": ":app", "dir": "app", "script": "app/build.gradle",
                "compile": {${compile.joinToString(", ")}},
                "compiles": [${compiles.joinToString(", ") { "\"$it\"" }}],
                "sources": {${compiles.joinToString(", ") { "\"$it\": [\"app/src/main/kotlin\"]" }}},
                "outputs": {$outputs},
                "classpaths": {"compileDebugKotlin": [${classpath.joinToString(", ")}]$other},
                "sections": {
                    "detekt": {"version": "2.0.0", "plugins": [], "classpath": ["$tool"], "tasks": [
                        {"name": "detektMain", "typed": true, "checked": true, "compile": "compileDebugKotlin",
                            "sources": [{"path": "app/src/main/kotlin"}]}
                    ]},
                    "lint": {"agp": "9.5.1", "classpath": ["$lintJar"]}
                }}"""
        )
        lenders.forEach { module ->
            old(root.resolve("$module/build.gradle"), "// $module\n")
            val fixtures = root.resolve("$module/build/classes/kotlin/testFixtures")
            old(fixtures.resolve("$module/Fixture.class"), "class")
            aged(fixtures)
        }
        unbuilt.forEach { module -> old(root.resolve("$module/build.gradle"), "// $module\n") }
        (used + lenders + unbuilt).forEach { module ->
            reported.resolve("%$module.json").writeText(
                """{"path": ":$module", "dir": "$module", "script": "$module/build.gradle",
                    "classes": ["$module/build/classes/kotlin/main"], "compiles": ["compileKotlin"],
                    "sources": {"compileKotlin": ["$module/src/main/kotlin"]},
                    "outputs": {"compileKotlin": "$module/build/classes/kotlin/main"}}"""
            )
        }
        apart.forEach { module ->
            old(root.resolve("$module/build.gradle"), "// $module\n")
            reported.resolve("%$module.json").writeText("""{"path": ":$module", "dir": "$module", "script": "$module/build.gradle"}""")
        }
        synced.git("add", ".")
        synced.git("commit", "--quiet", "-m", "wide")
        synced.git("tag", WIDE_RATCHET)
        host =
            hostOver(
                synced.home,
                synced.worktree,
                clock = { Instant.now() + ahead },
                fresh = fresh,
                classpaths = classpaths,
                refresher = refresher,
                git = ::looked,
            ) { wirings = it }
        detektBuild = SteeredBuild(host.build)
        detekt = DetektAnalyzer(true, SteeredHost(host, detektBuild, detektTools), detektTools)
        lint = LintAnalyzer(SteeredHost(host, SteeredBuild(host.build), lintTools))
        spotless = SpotlessAnalyzer(host)
    }

    private fun looked(root: Path, arguments: List<String>): String? {
        if (arguments.take(2) == BUILDS_ASKED) {
            looks.incrementAndGet()
        }
        return gitOutput(root, arguments)
    }

    fun content(index: Int, more: String = ""): String =
        "package app\n\nimport ${used.first()}.Api1\n\nfun file$index(api: Api1) = api.hashCode() + ${index + 1}\n" + FILLER + more

    fun target(relPath: String, content: String, worktree: Worktree = synced.worktree): Target =
        Target(worktree, relPath, content)

    private fun model(libraries: List<Path>) {
        val model = root.resolve("app/build/model/debug")
        val roots = libraries.indices.map { "library$it" } + used.map { ":@@:$it::debug" }
        val named =
            libraries.mapIndexed { index, jar -> """<library name="library$index" jars="$jar"/>""" } +
                used.map { """<library name=":@@:$it::debug" project=":$it"/>""" }
        old(model.resolve("module.xml"), """<lint-module type="LIBRARY" bootClassPath="" compileTarget="android-36"/>""")
        old(model.resolve("debug-artifact-dependencies.xml"), """<dependencies><compile roots="${roots.joinToString(",")}"/></dependencies>""")
        old(model.resolve("debug-artifact-libraries.xml"), "<libraries>${named.joinToString("")}</libraries>")
        old(
            model.resolve("debug.xml"),
            """<variant package="app" minSdkVersion="26" targetSdkVersion="36">
                <sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
                <artifact classOutputs="build/out/debug" type="MAIN"/>
            </variant>"""
        )
    }

    private fun source(file: Path, text: String) {
        Files.setLastModifiedTime(old(file, text), FileTime.fromMillis(WIDE_COMPILED - WRITTEN_BEFORE))
    }

    private fun old(file: Path, text: String): Path {
        file.parent.createDirectories()
        file.writeText(text)
        return aged(file)
    }

    private fun aged(file: Path): Path =
        Files.setLastModifiedTime(file, FileTime.fromMillis(WIDE_COMPILED))
}

private const val MODULE_FILES = 6
private val FILLER = (1..80).joinToString("") { "// a line of a source file that is about as long as lines are, numbered $it\n" }
private const val WRITTEN_BEFORE = 60_000L
private const val RATCHETED =
    """{"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["**/*.kt"]}], """ +
        """"ratchet": "$WIDE_RATCHET", "steps": [{"name": "ktlint", "state": "held"}]}"""
private const val NO_STEP_FILES = """{"bytes": "", "local": [], "fetched": []}"""
private val BUILDS_ASKED = listOf("ls-files", "--")
