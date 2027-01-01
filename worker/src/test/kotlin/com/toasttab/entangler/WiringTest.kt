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
import com.toasttab.entangler.analyzer.api.ResolvedTool
import com.toasttab.entangler.analyzer.api.antRegex
import com.toasttab.entangler.analyzer.buf.buf
import com.toasttab.entangler.analyzer.detekt.composeDetektVersion
import com.toasttab.entangler.analyzer.detekt.detekt
import com.toasttab.entangler.analyzer.lint.lint
import com.toasttab.entangler.analyzer.lint.lintVersion
import com.toasttab.entangler.analyzer.lint.runs
import com.toasttab.entangler.analyzer.spotless.spotless
import com.toasttab.entangler.analyzer.spotless.state
import com.toasttab.entangler.workspace.ProjectReport
import com.toasttab.entangler.workspace.StoredModel
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.isSource
import org.junit.jupiter.api.Test
import java.time.Instant

private const val BUILD =
    """{
  "follows": [{"tool": "detekt", "version": "2.0.0", "catalog": "gradle/libs.versions.toml", "key": "detekt"},
              {"tool": "android-lint", "version": "9.5.1", "catalog": "gradle/libs.versions.toml", "key": "agp"}],
  "shared": {"spotless": {"held": {"bytes": "AAEC", "local": [".editorconfig", "rules/build/libs/ktlint-rules.jar"], "fetched": ["/gradle/cache/ktlint-cli-1.8.0.jar"]}}},
  "projects": [
    {
      "path": ":", "dir": "", "script": "build.gradle", "scriptHash": "root",
      "sections": {
      "detekt": {"version": "2.0.0", "plugins": ["rules/build/libs/rules.jar"], "unable": "no repository holds it", "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "build-logic", "includes": ["**/*.kt", "**/*.kts"], "excludes": ["**/build/**"]}], "includes": ["**/*.kt", "**/*.kts"]}
      ]},
      "spotless": {"lib": ["/gradle/cache/spotless-lib-4.12.0.jar"], "formats": [
        {"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["build-logic/**/*.kt"]}],
         "excluded": [{"path": "", "includes": ["**/build/**"]}], "steps": [{"name": "ktlint", "state": "held"}]},
        {"name": "toml", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["gradle/libs.versions.toml"]}], "steps": [],
         "unable": "no repository holds it"}
      ]},
      "buf": {"dir": "", "exe": "/gradle/cache/buf.exe", "config": "buf.yaml", "configHash": "named", "format": true, "modules": []}},
      "tasks": {"detekt": ["detekt"], "spotlessCheck": ["spotless"], "check": ["detekt", "spotless"]},
      "umbrellas": ["build"]
    },
    {
      "path": ":app", "dir": "app", "script": "app/build.gradle", "scriptHash": "one", "synced": 2,
      "compile": {"models": ["app/build/model/debug"]},
      "sections": {
      "detekt": {"version": "2.0.0", "plugins": ["rules/build/libs/rules.jar", "io.nlopez.compose.rules:detekt:0.7.0"],
       "classpath": ["/gradle/cache/detekt-cli-2.0.0.jar"], "pluginClasspath": ["rules/build/libs/rules.jar", "/gradle/cache/detekt-0.7.0.jar"], "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "app/src/main/kotlin"}, {"path": "app/src/test/kotlin"}], "includes": ["**/*.kt"]},
        {"name": "detektTestFixturesSourceSet", "typed": false, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "app/src/testFixtures/kotlin"}]},
        {"name": "detektDebug", "typed": true, "compile": "compileDebugKotlin", "configs": ["config/typed.yml"], "baseline": "config/typed-baseline.xml", "jvmTarget": "21", "sources": [{"path": "app/src/main/kotlin"}],
         "compiler": {"languageVersion": "2.3", "apiVersion": null, "arguments": ["-Xcontext-parameters"], "optIn": ["app.Risky", "app.Other"], "explicitApi": "strict",
          "plugins": ["/gradle/cache/kotlin-parcelize-compiler-2.5.0.jar", "plugin/build/libs/plugin.jar"], "pluginOptions": ["plugin:app.plugin:report=<checkout>/build/report"]}},
        {"name": "detektRelease", "typed": true, "compile": "compileReleaseKotlin", "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "app/src/main/kotlin"}, {"path": "app/src/release/kotlin"}]}
      ]},
      "lint": {"agp": "9.5.1", "checks": ["rules/build/libs/lint-checks.jar"], "config": "config/lint.xml", "baseline": "config/lint-baseline.xml", "classpath": ["/gradle/cache/lint-gradle-32.5.1.jar"]},
      "spotless": {"lib": ["/gradle/cache/spotless-lib-4.12.0.jar"], "formats": [
        {"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "app", "includes": ["src/**/*.kt"]}], "steps": [{"name": "ktlint", "state": "held"}]},
        {"name": "kotlinGradle", "ending": "WINDOWS", "encoding": "UTF-8", "targets": [{"path": "app", "includes": ["*.gradle.kts"]}],
         "steps": [{"name": "ktlint", "state": "held"}, {"name": "licenseHeader", "state": "other"}]}
      ]},
      "buf": {"dir": "app", "exe": "/gradle/cache/buf.exe", "config": "/gradle/cache/buf-configuration.yaml", "workspace": "version: v2",
        "modules": [{"dir": "app/src/main/proto", "name": "src-main-proto", "linted": true},
                    {"dir": "app/build/extracted-include-protos/main", "name": "build-extracted--include--protos-main"}]}},
      "tasks": {"detekt": ["detekt"], "detektDebug": ["detekt-tr"], "lint": ["lint"], "lintDebug": ["lint"], "spotlessCheck": ["spotless"], "bufLint": ["buf"]},
      "umbrellas": ["check"]
    },
    {"path": ":app", "dir": "app", "script": "app/build.gradle", "scriptHash": "two", "synced": 1, "compile": {"models": []}, "sections": {"lint": {"agp": "9.6.0"}}}
  ]
}"""

private const val SOURCE = "app/src/main/kotlin/A.kt"

private class Synced(
    build: String = BUILD,
    appScript: String = "one",
    unsynced: List<String> = emptyList(),
    private val written: Map<String, Long> = emptyMap()
) {
    private val scripts = mapOf("build.gradle" to "root", "app/build.gradle" to appScript)
    val wiring =
        Wiring(SPANS, listOf(WiringReader(builtIn.parsers).build("", StoredModel.read(build)!!)), unsynced, builtIn, { scripts.getValue(it) }) {
            Instant.ofEpochMilli(written[it] ?: 0)
        }
}

class WiringTest {
    @Test
    fun `matches ant patterns the same way Gradle does`() {
        assertThat(antRegex("src/**/*.kt").matches("src/main/kotlin/A.kt")).isTrue()
        assertThat(antRegex("src/**/*.kt").matches("src/A.kt")).isTrue()
        assertThat(antRegex("src/**/*.kt").matches("other/src/A.kt")).isFalse()
        assertThat(antRegex("*.gradle.kts").matches("build.gradle.kts")).isTrue()
        assertThat(antRegex("*.gradle.kts").matches("nested/build.gradle.kts")).isFalse()
        assertThat(antRegex("**/build/**").matches("a/build/generated/A.kt")).isTrue()
        assertThat(antRegex("build/").matches("build/generated/A.kt")).isTrue()
        assertThat(antRegex("**/*.kt").matches("a/A.kts")).isFalse()
    }

    @Test
    fun `uses the nearest project's detekt task that includes the file`() {
        val wiring = Synced().wiring

        assertThat(wiring.detekt("app/src/main/kotlin/A.kt", false)!!.first).isSameInstanceAs(wiring.at("app")!!.detekt)
        assertThat(wiring.detekt("build-logic/rules/src/main/kotlin/Rule.kt", false)!!.first).isSameInstanceAs(wiring.at("")!!.detekt)
        assertThat(wiring.detekt("build-logic/rules/build/generated/Made.kt", false)).isNull()
        assertThat(wiring.detekt("app/src/main/kotlin/A.java", false)).isNull()
        assertThat(wiring.detekt("docs/Sample.kt", false)).isNull()
    }

    @Test
    fun `uses the build's separate typed task for type resolution`() {
        val wiring = Synced().wiring

        val (_, task) = wiring.detekt("app/src/main/kotlin/A.kt", true)!!

        assertThat(task.name).isEqualTo("detektDebug")
        assertThat(task.configs).containsExactly("config/typed.yml")
        assertThat(wiring.detekt("app/src/test/kotlin/ATest.kt", true)).isNull()
    }

    @Test
    fun `includes opt-ins and explicit API mode in the compiler arguments for a typed task`() {
        val wiring = Synced().wiring

        val compiler = wiring.detekt(SOURCE, true)!!.second.compiler!!

        assertThat(compiler.languageVersion).isEqualTo("2.3")
        assertThat(compiler.apiVersion).isNull()
        assertThat(compiler.arguments)
            .containsExactly("-Xcontext-parameters", "-opt-in", "app.Risky,app.Other", "-Xexplicit-api=strict")
            .inOrder()
        assertThat(compiler.plugins)
            .containsExactly("/gradle/cache/kotlin-parcelize-compiler-2.5.0.jar", "plugin/build/libs/plugin.jar")
            .inOrder()
        assertThat(compiler.pluginOptions).containsExactly("plugin:app.plugin:report=<checkout>/build/report")
        assertThat(compiler.unable).isNull()
        assertThat(wiring.detekt(SOURCE, false)!!.second.compiler).isNull()
    }

    @Test
    fun `ignores detekt tasks the plugin registers but the build never runs`() {
        val wiring = Synced().wiring

        assertThat(wiring.detekt("app/src/testFixtures/kotlin/Fixture.kt", false)).isNull()
        assertThat(wiring.detekt("app/src/release/kotlin/OnlyRelease.kt", true)).isNull()
    }

    @Test
    fun `skips malformed sections and rejects malformed models`() {
        val odd = BUILD.replace("\"lib\": [\"/gradle/cache/spotless-lib-4.12.0.jar\"]", "\"lib\": {\"jar\": true}")
        val model = WiringReader(builtIn.parsers).build("", StoredModel.read(odd)!!)
        val root = model.at("").single()

        assertThat(odd).isNotEqualTo(BUILD)
        assertThat(root.section("spotless")).isNull()
        assertThat(root.section("detekt")).isNotNull()
        assertThat(StoredModel.read(BUILD.replace("\"projects\": [", "\"projects\": 3, \"other\": ["))).isNull()
        assertThat(StoredModel.read("not json")).isNull()
    }

    @Test
    fun `an empty model round trips with its original format and no projects`() {
        val read = StoredModel.read(StoredModel(format = 3).text())!!

        assertThat(read.format).isEqualTo(3)
        assertThat(read.projects).isEmpty()
        assertThat(read.follows).isEmpty()
        assertThat(read.shared).isEmpty()
    }

    @Test
    fun `stores repeated project strings once and shares one instance after reading the model`() {
        val jar = "/gradle/cache/a-library-with-a-long-name-1.0.0.jar"
        val odd = listOf(jar, "~odd", "~~odder", "~7")
        val projects =
            (1..50).map { number ->
                parseObject("""{"path": ":p$number", "classes": [${odd.joinToString { "\"$it\"" }}], "offers": [["$jar"]]}""")!!
            }
        val stored = StoredModel(3, emptyList(), emptyMap(), projects)
        val plain = projects.sumOf { it.toString().length }

        val text = stored.text()
        val read = StoredModel.read(text)!!.projects.map(ProjectReport::of)

        assertThat(text.split(jar)).hasSize(2)
        assertThat(text.length).isLessThan(plain / 2)
        assertThat(read.map { it.path }).containsExactlyElementsIn((1..50).map { ":p$it" }).inOrder()
        assertThat(read.map { it.classes }.distinct()).containsExactly(odd)
        assertThat(read.first().offers.single().single()).isSameInstanceAs(read.last().classes.first())
        assertThat(StoredModel.read("""{"strings": [], "projects": [{"path": "~4"}]}""")).isNull()
        assertThat(StoredModel.read("""{"strings": [], "projects": [{"path": "~four"}]}""")).isNull()
    }

    @Test
    fun `includes all untyped detekt tasks when check runs none`() {
        val unchecked = WiringReader(builtIn.parsers).build("", StoredModel.read(BUILD.replace("\"checked\": true, ", ""))!!)
        val wiring = Wiring(SPANS, listOf(unchecked), emptyList(), builtIn, { "one" }) { Instant.EPOCH }

        assertThat(wiring.detekt("app/src/testFixtures/kotlin/Fixture.kt", false)!!.second.name).isEqualTo("detektTestFixturesSourceSet")
        assertThat(wiring.detekt(SOURCE, false)!!.second.name).isEqualTo("detekt")
    }

    @Test
    fun `includes any typed detekt task run by check regardless of configuration`() {
        val checked =
            BUILD.replace(
                "\"name\": \"detektRelease\", \"typed\": true, ",
                "\"name\": \"detektRelease\", \"typed\": true, \"checked\": true, "
            )
        val wiring =
            Wiring(
                SPANS,
                listOf(WiringReader(builtIn.parsers).build("", StoredModel.read(checked)!!)),
                emptyList(),
                builtIn,
                { "one" }
            ) { Instant.EPOCH }

        assertThat(wiring.detekt("app/src/release/kotlin/OnlyRelease.kt", true)!!.second.name).isEqualTo("detektRelease")
        assertThat(wiring.detekt(SOURCE, true)!!.second.name).isEqualTo("detektDebug")
    }

    @Test
    fun `uses only matching formats in the nearest project that don't exclude the file`() {
        val wiring = Synced().wiring

        assertThat(wiring.spotless(SOURCE)!!.second.map { it.name }).containsExactly("kotlin")
        assertThat(wiring.spotless("app/build.gradle.kts")!!.second.map { it.name }).containsExactly("kotlinGradle")
        assertThat(wiring.spotless("app/scripts/tool.kts")).isNull()
        assertThat(wiring.spotless("build-logic/rules/src/main/kotlin/Rule.kt")!!.second.map { it.name }).containsExactly("kotlin")
        assertThat(wiring.spotless("build-logic/rules/build/generated/Made.kt")).isNull()
        assertThat(wiring.spotless("gradle/libs.versions.toml")!!.second.single().unable).isEqualTo("no repository holds it")
    }

    @Test
    fun `uses the nearest project that lints the protobuf file's directory to run buf`() {
        val wiring = Synced().wiring
        val (inModule, holder) = wiring.buf("app/src/main/proto/acme/v1/item.proto")!!

        assertThat(inModule.dir to holder).isEqualTo("app" to "app/src/main/proto")
        assertThat(inModule.modules.map { it.name to it.linted })
            .containsExactly("src-main-proto" to true, "build-extracted--include--protos-main" to false)
            .inOrder()
        assertThat(wiring.buf("app/build/extracted-include-protos/main/acme/v1/dependency.proto")!!.first.dir).isEmpty()
        assertThat(wiring.buf("schema/acme/v1/item.proto")!!.second).isEmpty()
        assertThat(wiring.buf(SOURCE)).isNull()
    }

    @Test
    fun `looks up each format step's state by its id`() {
        val wiring = Synced().wiring
        val (spotless, formats) = wiring.spotless("app/build.gradle.kts")!!
        val state = wiring.state(formats.single().steps.first().state)!!

        assertThat(spotless.lib).containsExactly("/gradle/cache/spotless-lib-4.12.0.jar")
        assertThat(formats.single().steps.map { it.name to it.state }).containsExactly("ktlint" to "held", "licenseHeader" to "other").inOrder()
        assertThat(formats.single().ending to formats.single().encoding).isEqualTo("WINDOWS" to "UTF-8")
        assertThat(state.bytes).isEqualTo(byteArrayOf(0, 1, 2))
        assertThat(state.local).containsExactly(".editorconfig", "rules/build/libs/ktlint-rules.jar").inOrder()
        assertThat(state.fetched).containsExactly("/gradle/cache/ktlint-cli-1.8.0.jar")
        assertThat(wiring.state("other")).isNull()
    }

    @Test
    fun `uses the project synced with the worktree's build script`() {
        val first = Synced(appScript = "one")
        val second = Synced(appScript = "two")

        assertThat(first.wiring.at("app")!!.lint!!.agp).isEqualTo("9.5.1")
        assertThat(second.wiring.at("app")!!.lint!!.agp).isEqualTo("9.6.0")
        assertThat(first.wiring.outdated(SOURCE, "app") + second.wiring.outdated(SOURCE, "app")).isEmpty()
    }

    @Test
    fun `marks a file stale if its typed detekt task was synced before type resolution inputs were recorded`() {
        val typed = { more: String ->
            BUILD.replace(
                """"name": "detektDebug", "typed": true, "compile": "compileDebugKotlin", """,
                """"name": "inspect", "typed": true, $more"""
            )
        }

        assertThat(Synced(typed("")).wiring.outdated(SOURCE, "app"))
            .containsExactly("" to "app/build.gradle was synced by a worker that did not read what inspect resolves types against")
        assertThat(Synced(typed("")).wiring.outdated("app/src/test/kotlin/A.kt", "app")).isEmpty()
        assertThat(Synced(typed(""""compile": "compileDebugKotlin", """)).wiring.outdated(SOURCE, "app")).isEmpty()
        assertThat(Synced(typed(""""unknown": "the sync ran online", """)).wiring.outdated(SOURCE, "app")).isEmpty()
    }

    @Test
    fun `marks the file outdated when the missing input that blocked sync of its compile task appears`() {
        val waiting =
            BUILD.replace(
                """"scriptHash": "one", "synced": 2,""",
                """"scriptHash": "one", "synced": 2, "sources": {"compileDebugKotlin": ["app/src/main/kotlin"], "compileDebugUnitTestKotlin": ["app/src/test/kotlin"]},
                    "awaited": {"compileDebugKotlin": "core/build/libs/core.jar", "compileDebugUnitTestKotlin": "core/build/libs/core.jar"},
                    "unvisited": "FileCollection has no visitChildren","""
            )

        assertThat(Synced(waiting).wiring.outdated(SOURCE, "app")).isEmpty()
        assertThat(Synced(waiting).wiring.at("app")!!.unvisited).isEqualTo("FileCollection has no visitChildren")
        assertThat(Synced().wiring.at("app")!!.unvisited).isNull()
        assertThat(Synced(waiting, written = mapOf("core/build/libs/core.jar" to 1)).wiring.outdated(SOURCE, "app"))
            .containsExactly(
                "" to
                    "core/build/libs/core.jar was written since the sync, which could not say what compileDebugKotlin compiles against without it"
            )
        assertThat(
            Synced(waiting, written = mapOf("core/build/libs/core.jar" to 1)).wiring.outdated("app/src/androidTest/kotlin/A.kt", "app")
        ).isEmpty()
    }

    @Test
    fun `uses the last model and marks a never-synced build script outdated`() {
        val edited = Synced(appScript = "edited").wiring

        assertThat(edited.at("app")!!.lint!!.agp).isEqualTo("9.5.1")
        assertThat(edited.outdated(SOURCE, "app")).containsExactly("" to "app/build.gradle changed since it was synced")
    }

    @Test
    fun `marks files in an unsynced project stale when its build script or the settings script changes`() {
        val added = "added/src/main/kotlin/New.kt"
        val wiring = Synced().wiring

        assertThat(wiring.owner(SOURCE)!!.path).isEqualTo(":app")
        assertThat(wiring.owner(added)!!.path).isEqualTo(":")
        assertThat(wiring.outdated(added, "added")).isEmpty()
        assertThat(Synced(written = mapOf("added/build.gradle.kts" to 1)).wiring.outdated(added, "added"))
            .containsExactly("" to "added is not synced")
        assertThat(Synced(written = mapOf("settings.gradle" to 1)).wiring.outdated(added, "added")).containsExactly("" to "added is not synced")
        assertThat(Synced(written = mapOf("app/build.gradle" to 1, "other/settings.gradle" to 1)).wiring.outdated(added, "added")).isEmpty()
    }

    @Test
    fun `marks a project outdated if its build script changed after the build wrote its lint model`() {
        val reason = "" to "app/build.gradle was written again after a build made its lint model"

        fun outdated(model: Long, script: Long) =
            Synced(written = mapOf("app/build/model/debug/module.xml" to model, "app/build.gradle" to script)).wiring.outdated(SOURCE, "app")

        assertThat(outdated(model = 5, script = 9)).containsExactly(reason)
        assertThat(outdated(model = 5, script = 1)).isEmpty()
        assertThat(outdated(model = 1, script = 9)).isEmpty()
    }

    @Test
    fun `marks a file as outdated if its source set was missing at sync time`() {
        val listed = BUILD.replace(""""path": ":app",""", """"path": ":app", "sets": ["main", "test"],""")
        val before = Synced(listed, written = mapOf("app/src/androidTest" to 1)).wiring

        assertThat(before.outdated("app/src/androidTest/kotlin/OnDevice.kt", "app"))
            .containsExactly("" to "app/src/androidTest was added since it was synced")
        assertThat(before.outdated(SOURCE, "app")).isEmpty()
        assertThat(
            Synced(written = mapOf("app/src/androidTest" to 1)).wiring.outdated("app/src/androidTest/kotlin/OnDevice.kt", "app")
        ).isEmpty()
    }

    @Test
    fun `a file in a removed source set directory is not outdated`() {
        val listed = BUILD.replace(""""path": ":app",""", """"path": ":app", "sets": ["main", "test"],""")

        assertThat(Synced(listed).wiring.outdated("app/src/testFixtures/kotlin/Moved.kt", "app")).isEmpty()
    }

    @Test
    fun `marks a build outdated for its files if no model matches the worktree's build logic`() {
        val wiring = Synced(unsynced = listOf("", "tools")).wiring

        assertThat(wiring.outdated(SOURCE, "app")).containsExactly("" to "its build logic has no synced model")
        assertThat(wiring.outdated("tools/src/main/kotlin/Tool.kt", null).map { it.first }).containsExactly("", "tools").inOrder()
        assertThat(Synced(unsynced = listOf("tools")).wiring.outdated(SOURCE, "app")).isEmpty()
    }

    @Test
    fun `lists tasks that only repeat analyzer work`() {
        val tasks = Synced().wiring.tasks

        assertThat(tasks.covered.keys).containsExactly("detekt", "detektDebug", "lint", "lintDebug", "spotlessCheck", "bufLint")
        assertThat(tasks.covered["detektDebug"]).containsExactly("detekt-tr")
        assertThat(tasks.common()).containsExactly("spotlessCheck", "detekt", "detektDebug", "lint", "lintDebug", "bufLint").inOrder()
    }

    @Test
    fun `tasks are uncovered if the worker lacks any analyzer they run`() {
        val build =
            BUILD.replace(
                """"bufLint": ["buf"]""",
                """"bufLint": ["buf"], "sampleCheck": ["sample"], "bothCheck": ["detekt", "sample"]"""
            )
        val tasks = Synced(build = build).wiring.tasks

        assertThat(tasks.covered.keys).containsExactly("detekt", "detektDebug", "lint", "lintDebug", "spotlessCheck", "bufLint")
    }

    @Test
    fun `typed detekt tasks are not covered when the project's compile classpath is unknown`() {
        val compile = BUILD.lines().single { it.trim().startsWith("\"compile\": {\"models\": [\"app/") }

        val tasks = Synced(build = BUILD.replace(compile, "")).wiring.tasks

        assertThat(tasks.covered.keys).containsAtLeast("detekt", "spotlessCheck")
        assertThat(tasks.covered.keys).doesNotContain("detektDebug")
    }

    @Test
    fun `excludes detekt tasks from coverage when the project configures tasks of that type differently`() {
        val release = "\"compile\": \"compileReleaseKotlin\", \"configs\": [\"config/detekt.yml\"]"

        val tasks = Synced(build = BUILD.replace(release, release.replace("detekt.yml", "release.yml"))).wiring.tasks

        assertThat(tasks.covered.keys).containsAtLeast("detekt", "spotlessCheck")
        assertThat(tasks.covered.keys).doesNotContain("detektDebug")
    }

    @Test
    fun `identifies files a Spotless format covers but the worker doesn't check`() {
        val scripts = "[\"*.gradle.kts\"]"

        val tasks = Synced(build = BUILD.replace(scripts, "[\"*.gradle.kts\", \"docs/*.md\"]")).wiring.tasks

        assertThat(tasks.alsoReads(setOf("spotless"), listOf("app/build.gradle.kts", "app/docs/a.md"))).isEqualTo("app/docs/a.md")
        assertThat(tasks.alsoReads(setOf("detekt"), listOf("app/docs/a.md"))).isNull()
        assertThat(Synced().wiring.tasks.alsoReads(setOf("spotless"), listOf("app/docs/a.md"))).isNull()
    }

    @Test
    fun `when invoked, lint with dependency checks covers files outside its project`() {
        val lint = "\"lint\": {\"agp\": \"9.5.1\", "
        val judging = Synced(build = BUILD.replace(lint, "$lint\"dependencies\": true, ")).wiring.tasks
        val outside = listOf(SOURCE, "build-logic/src/main/kotlin/Plugin.kt")

        assertThat(judging.judgedBeyond("lint", "lintDebug", listOf("lintDebug"), outside)).isEqualTo(":app")
        assertThat(judging.judgedBeyond("lint", "lintDebug", listOf(":app:lintDebug"), outside)).isEqualTo(":app")
        assertThat(judging.judgedBeyond("lint", "lintDebug", listOf("app:lintDebug"), outside)).isEqualTo(":app")
        assertThat(judging.judgedBeyond("lint", "lintDebug", listOf(":other:lintDebug", "lint"), outside)).isNull()
        assertThat(judging.judgedBeyond("lint", "lintDebug", listOf("lintDebug"), listOf(SOURCE))).isNull()
        assertThat(judging.judgedBeyond("detekt", "detekt", listOf("detekt"), outside)).isNull()
        assertThat(Synced().wiring.tasks.judgedBeyond("lint", "lintDebug", listOf("lintDebug"), outside)).isNull()
    }

    @Test
    fun `tracks rule configs, baselines, rule sources and files covered by unread formats as task inputs`() {
        val tasks = Synced().wiring.tasks

        assertThat(tasks.alsoReads(setOf("spotless"), listOf("app/src/main/kotlin/A.kt", ".editorconfig"))).isEqualTo(".editorconfig")
        assertThat(tasks.alsoReads(setOf("lint"), listOf("app/src/main/java/A.java"))).isEqualTo("app/src/main/java/A.java")
        assertThat(tasks.alsoReads(setOf("detekt"), listOf("app/src/main/java/A.java", ".editorconfig"))).isNull()

        assertThat(tasks.alsoReads(setOf("detekt"), listOf("docs/a.md", "config/detekt.yml"))).isEqualTo("config/detekt.yml")
        assertThat(tasks.alsoReads(setOf("detekt-tr"), listOf("config/typed-baseline.xml"))).isEqualTo("config/typed-baseline.xml")
        assertThat(tasks.alsoReads(setOf("detekt-tr"), listOf("config/baseline.xml"))).isNull()
        assertThat(tasks.alsoReads(setOf("spotless"), listOf("rules/src/main/kotlin/Rule.kt"))).isEqualTo("rules/src/main/kotlin/Rule.kt")
        assertThat(tasks.alsoReads(setOf("spotless"), listOf("gradle/libs.versions.toml"))).isEqualTo("gradle/libs.versions.toml")
        assertThat(tasks.alsoReads(setOf("lint"), listOf("app/src/main/AndroidManifest.xml"))).isEqualTo("app/src/main/AndroidManifest.xml")
        assertThat(tasks.alsoReads(setOf("detekt", "spotless"), listOf("app/src/main/AndroidManifest.xml", "app/src/main/kotlin/A.kt"))).isNull()
    }

    @Test
    fun `lint also reads Gradle files except the project's own scripts`() {
        val tasks = Synced().wiring.tasks

        assertThat(tasks.alsoReads(setOf("lint"), listOf("app/build.gradle", "app/build.gradle.kts", "settings.gradle", "build.gradle.kts")))
            .isNull()
        assertThat(tasks.alsoReads(setOf("lint"), listOf("app/build.gradle", "gradle/publishing.gradle"))).isEqualTo("gradle/publishing.gradle")
        assertThat(tasks.alsoReads(setOf("lint"), listOf("gradle/libs.versions.toml"))).isEqualTo("gradle/libs.versions.toml")
    }

    @Test
    fun `alsoReads includes non-XML resources for lint but excludes source set XML resources`() {
        val tasks = Synced().wiring.tasks
        val resources =
            listOf(
                "app/src/main/res/values/strings.xml",
                "app/src/debug/res/values-fr-rCA/strings.xml",
                "src/main/res/values/dimens.xml",
                "app/src/main/res/layout/a.xml",
                "app/src/main/res/layout-land/a.xml",
                "app/src/main/res/drawable-v24/shape.xml",
                "app/src/main/res/menu/actions.xml",
                "app/src/main/res/navigation/graph.xml",
                "app/src/main/res/xml/rules.xml",
                "app/src/main/res/color/tint.xml",
                "app/src/main/res/anim/fade.xml",
            )

        assertThat(tasks.alsoReads(setOf("lint"), resources)).isNull()
        assertThat(resources.all(::isSource)).isTrue()
        assertThat(tasks.alsoReads(setOf("lint"), resources + "app/src/main/res/drawable-hdpi/icon.png"))
            .isEqualTo("app/src/main/res/drawable-hdpi/icon.png")
        assertThat(tasks.alsoReads(setOf("lint"), listOf("app/src/main/res/font/body.ttf"))).isEqualTo("app/src/main/res/font/body.ttf")
        assertThat(tasks.alsoReads(setOf("detekt", "spotless"), listOf("app/src/main/res/drawable-hdpi/icon.png"))).isNull()
        assertThat(tasks.alsoReads(setOf("lint"), listOf("app/values/strings.xml"))).isEqualTo("app/values/strings.xml")
        assertThat(tasks.alsoReads(setOf("lint"), listOf("app/src/main/res/layout.xml"))).isEqualTo("app/src/main/res/layout.xml")
        assertThat(tasks.alsoReads(setOf("lint"), listOf("app/src/main/assets/res/layout/a.xml")))
            .isEqualTo("app/src/main/assets/res/layout/a.xml")
        assertThat(isSource("app/src/main/res/drawable-hdpi/icon.png")).isFalse()
        assertThat(isSource("app/src/main/AndroidManifest.xml")).isFalse()
    }

    @Test
    fun `tracks buf settings as task inputs even though no analyzer checks their edits`() {
        val tasks = Synced().wiring.tasks

        assertThat(tasks.alsoReads(setOf("buf"), listOf("app/src/main/proto/acme/v1/item.proto", "buf.yaml"))).isEqualTo("buf.yaml")
        assertThat(tasks.alsoReads(setOf("buf"), listOf("app/buf.lock"))).isEqualTo("app/buf.lock")
        assertThat(tasks.alsoReads(setOf("buf"), listOf("schema/buf.work.yaml"))).isEqualTo("schema/buf.work.yaml")
        assertThat(tasks.alsoReads(setOf("buf"), listOf("app/src/main/proto/acme/v1/item.proto"))).isNull()
        assertThat(tasks.alsoReads(setOf("spotless"), listOf("buf.yaml"))).isNull()
    }

    @Test
    fun `lists each resolved analyzer once with its version and runtime jars`() {
        val tools = Synced().wiring.tools()

        assertThat(tools).containsExactly(
            ResolvedTool("detekt", "2.0.0", emptyList(), "no repository holds it"),
            ResolvedTool("detekt", "2.0.0", listOf("/gradle/cache/detekt-cli-2.0.0.jar"), null),
            ResolvedTool("detekt rules", null, listOf("rules/build/libs/rules.jar", "/gradle/cache/detekt-0.7.0.jar"), null),
            ResolvedTool("lint", "32.5.1", listOf("/gradle/cache/lint-gradle-32.5.1.jar"), null),
        )
    }

    @Test
    fun `uses the build's lint version or defaults to the Android Gradle plugin version`() {
        val named = Synced(BUILD.replace("\"lint\": {\"agp\": \"9.5.1\", ", "\"lint\": {\"agp\": \"9.5.1\", \"version\": \"33.0.0\", ")).wiring

        assertThat(Synced().wiring.at("app")!!.lint!!.runs).isEqualTo("32.5.1")
        assertThat(named.at("app")!!.lint!!.runs).isEqualTo("33.0.0")
    }

    @Test
    fun `lists rule jars built in the repository`() {
        val wiring = Synced().wiring

        assertThat(wiring.artifacts())
            .containsExactly("rules/build/libs/ktlint-rules.jar", "rules/build/libs/lint-checks.jar", "rules/build/libs/rules.jar")
    }

    @Test
    fun `derives lint's version by adding 23 to the Android Gradle plugin's major version`() {
        assertThat(lintVersion("9.5.1")).isEqualTo("32.5.1")
        assertThat(lintVersion("9.6.0-alpha01")).isEqualTo("32.6.0-alpha01")
        assertThat(lintVersion("unknown")).isNull()
        assertThat(composeDetektVersion("io.nlopez.compose.rules:detekt:0.7.0")).isEqualTo("0.7.0")
        assertThat(composeDetektVersion("dev.detekt:detekt-rules-ktlint-wrapper:2.0.0")).isNull()
    }
}
