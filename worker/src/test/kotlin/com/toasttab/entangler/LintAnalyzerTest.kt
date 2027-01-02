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
import com.toasttab.entangler.analyzer.api.Build
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.configurations
import com.toasttab.entangler.analyzer.lint.LintAnalyzer
import com.toasttab.entangler.analyzer.lint.declaredInSources
import com.toasttab.entangler.analyzer.lint.existing
import com.toasttab.entangler.analyzer.lint.lintFolders
import com.toasttab.entangler.analyzer.lint.resourcesBeside
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val RESOURCES = "app/src/main/res"
private const val MISSING = "Class referenced in the layout file, `%s`, was not found in the project or the libraries"

private fun resources(root: Path, vararg files: String) {
    files.forEach { root.resolve("$RESOURCES/$it").apply { parent.createDirectories() }.writeText("<merge/>\n") }
}

private const val ROOT_PROJECT = """{"path": ":", "dir": ""}"""

private fun skipped(directory: Path, resolved: String): String {
    val lint = """{"agp": "9.5.1", $resolved}"""
    val app = """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": []}, "sections": {"lint": $lint}}"""
    val engine = SyncedEngine(directory, ROOT_PROJECT, app)
    return (LintAnalyzer(engine.host).plan(engine.target("app/src/main/kotlin/A.kt", "class A\n")) as Plan.Skip).reason
}

class LintAnalyzerTest {
    @Test
    fun `if git cannot list builds, skips only files lint reads`() {
        val plans =
            unlisted(
                root,
                listOf("app/src/main/kotlin/A.kt", "app/build.gradle.kts", "app/src/main/res/values/strings.xml", "README.md"),
                ::LintAnalyzer,
            )

        assertThat(plans).containsExactly(UNLISTED, UNLISTED, UNLISTED, "NotApplicable").inOrder()
    }

    @Test
    fun `skips the manifest and names the lint task if the module runs lint, otherwise leaves it uncovered`() {
        val tasks = """"tasks": {"lintDebug": ["lint"], "lint": ["lint"], "check": ["lint", "detekt"]}"""
        val linted = """{"path": ":app", "dir": "app", "script": "app/build.gradle", $tasks, "sections": {"lint": {"agp": "9.5.1"}}}"""
        val plain = """{"path": ":app", "dir": "app", "script": "app/build.gradle", $tasks}"""
        val manifest = "app/src/main/AndroidManifest.xml"

        val plans =
            listOf(linted, plain).mapIndexed { index, app ->
                val engine = SyncedEngine(root.resolve("engine$index"), ROOT_PROJECT, app)
                val plan = LintAnalyzer(engine.host).plan(engine.target(manifest, "<manifest/>\n"))
                (plan as? Plan.Skip)?.reason ?: plan.toString()
            }

        assertThat(plans)
            .containsExactly("a manifest is not a file lint is run on here: :app:lint reads it, so run that with Gradle", "NotApplicable")
            .inOrder()
    }

    @Test
    fun `a file outside synced lint projects waits for a stale build to sync and is uncovered otherwise`() {
        val stale = """{"path": ":app", "dir": "app", "script": "app/build.gradle.kts", "scriptHash": "0"}"""
        val waits = "a build script changed since the build was synced: whether lint is run on the file is known once it is synced again true"
        val files =
            listOf(
                "app/src/main/kotlin/A.kt",
                "app/build.gradle.kts",
                "app/src/main/res/values/strings.xml",
                "app/src/main/AndroidManifest.xml",
                "app/tools/build.gradle.kts",
                "app/notes.md",
            )
        val told = { plan: Plan -> (plan as? Plan.Skip)?.run { "$reason $sync" } ?: plan.toString() }
        val plans = { host: Host, engine: SyncedEngine -> files.map { told(LintAnalyzer(host).plan(engine.target(it, ""))) } }
        val current = SyncedEngine(root.resolve("current"), ROOT_PROJECT, """{"path": ":app", "dir": "app", "script": "app/build.gradle"}""")
        val engine = SyncedEngine(root.resolve("engine"), ROOT_PROJECT, stale, runner = SyncedOnce())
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

        val synced = plans(current.host, current)
        val waiting = plans(engine.host, engine)
        val left = plans(settled, engine)

        assertThat(synced.distinct()).containsExactly("NotApplicable")
        assertThat(waiting).containsExactly(waits, waits, waits, waits, waits, "NotApplicable").inOrder()
        assertThat(left.distinct()).containsExactly("NotApplicable")
    }

    @TempDir
    lateinit var root: Path

    @Test
    fun `runs lint from resolved jars and explains why it skips lint if a jar is missing or none resolved`() {
        val jar = root.resolve("lint-gradle-32.5.1.jar").also { it.writeText("") }
        val gone = root.resolve("gone.jar")

        assertThat(skipped(root.resolve("resolved"), """"classpath": ["$jar"]""")).isEqualTo(
            "no worktree has built a lint model that covers app/src/main (the sync named no task that writes one)"
        )
        assertThat(skipped(root.resolve("missing"), """"classpath": ["$jar", "$gone"]""")).isEqualTo("$gone is gone, a jar of lint: sync again")
        assertThat(skipped(root.resolve("unable"), """"unable": "Could not find com.android.tools.lint:lint-gradle:32.5.1.""""))
            .isEqualTo("Gradle could not resolve lint's jars: Could not find com.android.tools.lint:lint-gradle:32.5.1.")
        assertThat(skipped(root.resolve("unreported"), """"classpath": []"""))
            .isEqualTo("the build was synced before a sync reported lint's jars: sync again")
    }

    @Test
    fun `skips lint and requests a resync if the module lacks a classpath and its build script changed since sync`() {
        val jar = root.resolve("lint-gradle-32.5.1.jar").also { it.writeText("") }
        val app =
            """{"path": ":app", "dir": "app", "script": "app/build.gradle.kts", "scriptHash": "0", "compile": {"models": ["app/build/model/debug"]},
                "sections": {"lint": {"agp": "9.5.1", "classpath": ["$jar"]}}}"""
        val engine = SyncedEngine(root.resolve("engine"), ROOT_PROJECT, app)
        engine.synced.main.resolve("app/build.gradle.kts").writeText("plugins {}\n")

        val skipped = LintAnalyzer(engine.host).plan(engine.target("app/src/main/kotlin/A.kt", "class A\n")) as Plan.Skip

        assertThat(skipped.reason)
            .isEqualTo("a build script changed since the build was synced: what app/src/main compiles against is known once it is synced again")
        assertThat(skipped.sync).isTrue()
    }

    @Test
    fun `passes the other XML resources from the file's source set and main to lint`() {
        resources(root, "layout/screen.xml", "layout-land/screen.xml", "values/ids.xml", "menu/actions.xml", "drawable/icon.png")
        resources(root, "../../debug/res/layout/probe.xml", "../../debug/res/values/ids.xml", "../../release/res/values/ids.xml")
        val debug = "app/src/debug/res"

        assertThat(resourcesBeside(root, "$RESOURCES/layout/screen.xml"))
            .containsExactly("$RESOURCES/layout-land/screen.xml", "$RESOURCES/menu/actions.xml", "$RESOURCES/values/ids.xml")
            .inOrder()
        assertThat(resourcesBeside(root, "$debug/layout/probe.xml")).containsExactly(
            "$debug/values/ids.xml",
            "$RESOURCES/layout-land/screen.xml",
            "$RESOURCES/layout/screen.xml",
            "$RESOURCES/menu/actions.xml",
            "$RESOURCES/values/ids.xml",
        )
        assertThat(resourcesBeside(root, "absent/src/main/res/layout/screen.xml")).isEmpty()
    }

    @Test
    fun `compares same-named layouts across resource configurations`() {
        resources(root, "layout/screen.xml", "layout-land/screen.xml", "layout-sw600dp-land/screen.xml", "layout-land/other.xml")
        resources(root, "layouts/screen.xml", "menu/screen.xml", "drawable/screen.xml")

        assertThat(configurations(root, "$RESOURCES/layout/screen.xml", Files::exists))
            .containsExactly("$RESOURCES/layout-land/screen.xml", "$RESOURCES/layout-sw600dp-land/screen.xml")
            .inOrder()
        assertThat(configurations(root, "$RESOURCES/layout-land/screen.xml", Files::exists))
            .containsExactly("$RESOURCES/layout-sw600dp-land/screen.xml", "$RESOURCES/layout/screen.xml")
            .inOrder()
    }

    @Test
    fun `compares values files with translations and skips files with no peers of the same type`() {
        resources(root, "values/strings.xml", "values-fr/strings.xml", "values-fr/plurals.xml", "drawable-v24/shape.xml")

        assertThat(configurations(root, "$RESOURCES/values/strings.xml", Files::exists)).containsExactly("$RESOURCES/values-fr/strings.xml")
        assertThat(configurations(root, "$RESOURCES/drawable-v24/shape.xml", Files::exists)).isEmpty()
        assertThat(configurations(root, "$RESOURCES/menu/actions.xml", Files::exists)).isEmpty()
    }

    @Test
    fun `skips files deleted after the directory listing`() {
        resources(root, "layout/screen.xml", "layout-land/screen.xml")

        assertThat(configurations(root, "$RESOURCES/layout/screen.xml") { false }).isEmpty()
    }

    @Test
    fun `treats a missing class as declared if its module has a matching source file`() {
        val module = root.resolve("app")
        listOf("src/main/kotlin/com/example/Dial.kt", "src/debug/java/com/example/Probe.java").forEach {
            module.resolve(it).apply { parent.createDirectories() }.writeText("")
        }

        assertThat(declaredInSources(module, MISSING.format("com.example.Dial"), Files::exists)).isTrue()
        assertThat(declaredInSources(module, MISSING.format("com.example.Dial\$Hand"), Files::exists)).isTrue()
        assertThat(declaredInSources(module, MISSING.format("com.example.Probe.Tip"), Files::exists)).isTrue()
        assertThat(declaredInSources(module, MISSING.format("com.example.Dail"), Files::exists)).isFalse()
        assertThat(declaredInSources(module, MISSING.format("com.other.Dial"), Files::exists)).isFalse()
        assertThat(declaredInSources(module, "names no class", Files::exists)).isFalse()
        assertThat(declaredInSources(root.resolve("absent"), MISSING.format("com.example.Dial"), Files::exists)).isFalse()
    }

    @Test
    fun `lint gets existing test and fixture folders and the file's folder in lint's working tree`() {
        val tree = root.resolve("tree")
        val unit = listOf("app/src/test/java", "app/src/test/kotlin").map(root::resolve)
        val folders = TestFolders(unit, listOf(root.resolve("app/src/androidTest/kotlin")), listOf(root.resolve("app/src/testFixtures/kotlin")))
        listOf(unit[1], folders.fixtures[0]).forEach { it.createDirectories() }

        val told = lintFolders(existing(folders, Files::exists), root, tree, tree.resolve("app/src/test/kotlin/com/example/ATest.kt"))

        assertThat(told.unitTests).containsExactly("$root/app/src/test/kotlin", "$tree/app/src/test/kotlin").inOrder()
        assertThat(told.instrumentedTests).isEmpty()
        assertThat(told.testFixtures).containsExactly("$root/app/src/testFixtures/kotlin")
    }
}
