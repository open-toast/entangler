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
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.reaches
import com.toasttab.entangler.analyzer.buf.BufAnalyzer
import com.toasttab.entangler.analyzer.detekt.DetektAnalyzer
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.lint.LintAnalyzer
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.spotless.SpotlessAnalyzer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val HOUR = 3_600_000L

private fun told(plan: Plan): String =
    when (plan) {
        Plan.NotApplicable -> "not applicable"
        is Plan.Skip -> "skip ${plan.code} ${plan.reason} ${plan.tasks} ${plan.sync}"
        is Plan.Run -> "run ${plan.fingerprint} ${plan.session?.name} ${plan.session?.environments}"
    }

private fun files(root: Path): List<String> =
    Files.walk(root).use { walk ->
        walk
            .filter { it.isRegularFile() && (!it.startsWith(root.resolve(".git")) || it.parent == root.resolve(".git")) }
            .map { root.relativize(it).toString() }
            .sorted()
            .toList()
    }

private class Tried(
    val changing: List<String>,
    val unsaid: List<String>
)

private fun unsaid(analyzer: Analyzer, target: Target, vararg changed: String): List<String> =
    changed.filter { !analyzer.reads(target, it) }

/**
 * Restoring a class file counts as a write even after resetting its modification time. Replan [target] after restoration
 * or the next comparison can pick up the previous write.
 */
private fun tried(analyzer: Analyzer, target: Target, added: List<String>): Tried {
    val root = target.checkout.root
    var before = told(analyzer.plan(target))
    val changing =
        (files(root) + added).distinct().filter { relPath ->
            val file = root.resolve(relPath)
            val held = if (file.exists()) file.readBytes() to Files.getLastModifiedTime(file) else null
            val made = generateSequence(file.parent) { it.parent }.takeWhile { !it.exists() }.toList()
            file.parent.createDirectories()
            file.writeBytes((held?.first ?: ByteArray(0)) + '\n'.code.toByte())
            Files.setLastModifiedTime(file, FileTime.fromMillis((held?.second?.toMillis() ?: System.currentTimeMillis()) + HOUR))
            val after = told(analyzer.plan(target))
            if (held == null) {
                file.deleteExisting()
                made.forEach { it.deleteExisting() }
            } else {
                file.writeBytes(held.first)
                Files.setLastModifiedTime(file, held.second)
            }
            val changed = after != before
            before = told(analyzer.plan(target))
            changed
        }
    return Tried(changing, changing.filter { !analyzer.reads(target, it) })
}

private val ADDED =
    listOf(
        ".editorconfig",
        ".gitignore",
        "app/.editorconfig",
        "app/.gitignore",
        "app/lint.xml",
        "app/build.gradle.kts",
        "app/src/main/kotlin/app/Added.kt",
        "app/src/main/res/values/added.xml",
        "app/src/extra/kotlin/app/Added.kt",
        "app/build/out/debug/app/Added.class",
        "app/build/model/debug/added.xml",
        "lib1/src/main/kotlin/lib1/Added.kt",
        "lib1/src/main/kotlin/lib1/Api1.java",
        "lib1/build/classes/kotlin/main/lib1/Added.class",
        "lib1/build.gradle.kts",
        "settings.gradle",
        "settings.gradle.kts",
        "gradle.properties",
        "gradle/libs.versions.toml",
        "buildSrc/src/main/kotlin/Added.kt",
        "config/detekt.yml",
        "config/baseline.xml",
        "config/lint-baseline.xml",
        "config/lint.xml",
        "config/buf.yaml",
        "app/buf.yaml",
        "app/added.proto",
        "rules/build/libs/rules.jar",
    )

private val SYNC_READS =
    arrayOf(
        "settings.gradle",
        "settings.gradle.kts",
        "gradle.properties",
        "gradle/libs.versions.toml",
        "gradle/plugin.gradle",
        "buildSrc/src/main/kotlin/Added.kt",
        "app/build.gradle.kts",
        "app/src/build.gradle",
        "app/src/extra/kotlin/app/Added.kt",
        "app/build/model/debug/module.xml",
        "gradlew",
        ".gitignore",
        "lib1/.gitignore",
        ".git/index",
    )

private fun wide(
    directory: Path,
    also: List<String> = emptyList(),
    apart: List<String> = emptyList(),
    lenders: List<String> = emptyList(),
    unbuilt: List<String> = emptyList(),
    release: List<String>? = null,
    variants: String? = null,
): WideBuild {
    val build =
        WideBuild(
            directory,
            jars = 2,
            modules = 2,
            files = 2,
            moduleFiles = 2,
            also = also,
            apart = apart,
            lenders = lenders,
            unbuilt = unbuilt,
            release = release,
            variants = variants,
        )
    build.detektTools.reply = { told() }
    build.lintTools.reply = { told() }
    build.root.resolve("unused/src/main/kotlin/unused").createDirectories().resolve("Unused.kt").writeText("package unused\n")
    return build
}

class ReadsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `typed detekt reports every input that affects planning and excludes sources off the classpath`() {
        val build = wide(temporary)
        val target = build.target(build.sources.first(), build.content(1))

        val tried = tried(build.detekt, target, ADDED)

        assertThat(tried.changing).containsAtLeast("app/build.gradle", "app/src/main/kotlin/app/File2.kt", "lib1/src/main/kotlin/lib1/Api1.kt")
        assertThat(tried.unsaid).isEmpty()
        assertThat(unsaid(build.detekt, target, *SYNC_READS, "app/src/main/res/values/added.xml", "lib1/src/main/proto/added.proto")).isEmpty()
        assertThat(unsaid(build.detekt, target, "lib1/src/main/kotlin/lib1/Api1.java", "app/src/main/kotlin/app/Added.java")).isEmpty()
        assertThat(build.detekt.reads(target, "unused/src/main/kotlin/unused/Unused.kt")).isFalse()
    }

    @Test
    fun `detekt without type resolution tracks every plan input and ignores unrelated sources`() {
        val tool = temporary.resolve("detekt-cli.jar").createFile()
        val task =
            """{"name": "detekt", "checked": true, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml",
                "sources": [{"path": "app/src"}]}"""
        val app =
            """{"path": ":app", "dir": "app", "script": "app/build.gradle",
                "sections": {"detekt": {"version": "2.0.0", "classpath": ["$tool"], "pluginClasspath": ["rules/build/libs/rules.jar"],
                    "tasks": [$task]}}}"""
        val engine = SyncedEngine(temporary.resolve("engine"), """{"path": ":", "dir": ""}""", app)
        val root = engine.synced.main
        jarOf(root.resolve("rules/build/libs/rules.jar").also { it.parent.createDirectories() }, "a rule")
        root.resolve("config").createDirectories().resolve("detekt.yml").writeText("style:\n")
        root.resolve("app/src").createDirectories().resolve("B.kt").writeText("class B\n")
        root.resolve("app/build.gradle").writeText("// app\n")
        val tools = ScriptedTools<DetektSettings>(kept = 1)
        val analyzer = DetektAnalyzer(false, SteeredHost(engine.host, SteeredBuild(engine.host.build), tools), tools)
        val target = engine.target("app/src/A.kt", "class A\n")

        val tried = tried(analyzer, target, ADDED)

        assertThat(tried.changing).containsAtLeast("config/baseline.xml", "config/detekt.yml")
        assertThat(tried.unsaid).isEmpty()
        assertThat(unsaid(analyzer, target, "rules/build/libs/rules.jar", "app/build.gradle")).isEmpty()
        assertThat(analyzer.reads(target, "app/src/B.kt")).isFalse()
    }

    @Test
    fun `lint tracks every plan input and ignores sources in modules outside the compile classpath`() {
        val build = wide(temporary)
        val target = build.target(build.sources.first(), build.content(1))

        val tried = tried(build.lint, target, ADDED)

        assertThat(tried.changing).containsAtLeast("app/build.gradle", "app/build/model/debug/module.xml", "app/lint.xml")
        assertThat(tried.unsaid).isEmpty()
        assertThat(
            unsaid(
                build.lint,
                target,
                *SYNC_READS,
                "app/src/main/kotlin/app/File2.kt",
                "app/src/main/AndroidManifest.xml",
                "lib1/src/main/AndroidManifest.xml"
            )
        ).isEmpty()
        assertThat(build.lint.reads(target, "unused/src/main/kotlin/unused/Unused.kt")).isFalse()
    }

    @Test
    fun `Spotless tracks every plan input and ignores unrelated sources`() {
        val lib = temporary.resolve("spotless-lib.jar").createFile().toString()
        val format =
            """{"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["**/*.kt"]}],
                "steps": [{"name": "ktlint", "state": "held"}]}"""
        val spotless = """{"spotless": {"lib": ["$lib"], "formats": [$format]}}"""
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": $spotless}"""
        val state = """{"bytes": "", "local": ["config/header.txt", "rules/build/libs/rules.jar"], "fetched": []}"""
        val engine = SyncedEngine(temporary.resolve("engine"), rootProject, """{"path": ":app", "dir": "app"}""", mapOf("held" to state))
        val root = engine.synced.main
        jarOf(root.resolve("rules/build/libs/rules.jar").also { it.parent.createDirectories() }, "a rule")
        root.resolve("config").createDirectories().resolve("header.txt").writeText("// header\n")
        root.resolve("app/src").createDirectories().resolve("B.kt").writeText("class B\n")
        root.resolve("build.gradle").writeText("// root\n")
        val analyzer = SpotlessAnalyzer(engine.host)
        val target = engine.target("app/src/A.kt", "class A\n")

        val tried = tried(analyzer, target, ADDED)

        assertThat(tried.changing).containsAtLeast(".editorconfig", "app/.editorconfig", "config/header.txt", "rules/build/libs/rules.jar")
        assertThat(tried.unsaid).isEmpty()
        assertThat(unsaid(analyzer, target, "build.gradle", ".gitignore", "app/.gitattributes", ".git/HEAD")).isEmpty()
        assertThat(analyzer.reads(target, "app/src/B.kt")).isFalse()
    }

    @Test
    fun `ratcheted Spotless tracks every plan input and ignores unrelated files in the same directory`() {
        val lib = temporary.resolve("spotless-lib.jar").createFile().toString()
        val format =
            """{"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["**/*.kt"]}],
                "ratchet": "HEAD", "steps": [{"name": "ktlint", "state": "held"}]}"""
        val spotless = """{"spotless": {"lib": ["$lib"], "formats": [$format]}}"""
        val rootProject = """{"path": ":", "dir": "", "script": "build.gradle", "sections": $spotless}"""
        val engine =
            SyncedEngine(
                temporary.resolve("engine"),
                rootProject,
                """{"path": ":app", "dir": "app"}""",
                mapOf("held" to """{"bytes": "", "local": [], "fetched": []}""")
            )
        val root = engine.synced.main
        root.resolve("app/src").createDirectories().resolve("B.kt").writeText("class B\n")
        root.resolve("app/src/A.kt").writeText("class A\n")
        root.resolve("build.gradle").writeText("// root\n")
        engine.synced.git("add", ".")
        engine.synced.git("commit", "--quiet", "-m", "sources")
        val analyzer = SpotlessAnalyzer(engine.host)
        val kept = engine.target("app/src/A.kt", "class A\n\nclass More\n")
        val new = engine.target("app/src/New.kt", "class New\n")
        val added = ADDED + listOf("app/src/Added.kt", "app/src/.gitignore", "app/src/notes.txt")

        val unsaid = listOf(kept, new).flatMap { tried(analyzer, it, added).unsaid }

        assertThat(unsaid).isEmpty()
        assertThat(unsaid(analyzer, kept, "app/src/.gitignore", ".gitignore", ".git/index", ".git/info/exclude")).isEmpty()
        assertThat(listOf(kept, new).map { analyzer.reads(it, "app/src/B.kt") }).containsExactly(false, false)
    }

    @Test
    fun `buf tracks every plan input and ignores non-protobuf files`() {
        val exe = temporary.resolve("buf.exe").createFile()
        val app = """{"path": ":app", "dir": "app", "sections": {"buf": {"dir": "app", "exe": "$exe", "config": "config/buf.yaml"}}}"""
        val engine = SyncedEngine(temporary.resolve("engine"), """{"path": ":", "dir": ""}""", app)
        val root = engine.synced.main
        root.resolve("config").createDirectories().resolve("buf.yaml").writeText("version: v2\n")
        root.resolve("app").createDirectories().resolve("other.proto").writeText("syntax = \"proto3\";\n")
        root.resolve("app/notes.txt").writeText("notes\n")
        val analyzer = BufAnalyzer(engine.host)
        val target = engine.target("app/item.proto", "syntax = \"proto3\";\n")

        val tried = tried(analyzer, target, ADDED)

        assertThat(tried.changing).containsAtLeast("app/other.proto", "config/buf.yaml")
        assertThat(tried.unsaid).isEmpty()
        assertThat(
            unsaid(analyzer, target, "app/added.proto", "app/deep/buf.yaml", "app/buf.lock", ".gitignore", ".git/index", "$exe")
        ).isEmpty()
        assertThat(analyzer.reads(target, "app/notes.txt")).isFalse()
    }

    @Test
    fun `detekt with type resolution and lint track missing compile inputs from sync even outside all modules`() {
        val build = wide(temporary, also = listOf("generated/extra"))
        val target = build.target(build.sources.first(), build.content(1))

        val tried = tried(build.detekt, target, listOf("generated/extra/Added.class"))

        assertThat(tried.changing).contains("generated/extra/Added.class")
        assertThat(tried.unsaid).isEmpty()
        assertThat(build.lint.reads(target, "generated/extra/Added.class")).isTrue()
    }

    @Test
    fun `detekt with type resolution and lint track files in compile dependency modules and skip unrelated modules`() {
        val build = wide(temporary, also = listOf("extra/build/made"), apart = listOf("extra"))
        build.root.resolve("extra/build/made/extra").createDirectories().resolve("Made.class").writeText("class")
        val target = build.target(build.sources.first(), build.content(1))
        val other = "extra/src/main/kotlin/extra/Other.kt"
        val unused = "unused/src/main/kotlin/unused/Unused.kt"

        val reading = listOf(build.detekt, build.lint).flatMap { listOf(it.reads(target, other), it.reads(target, unused)) }

        assertThat(reading).containsExactly(true, false, true, false).inOrder()
    }

    @Test
    fun `the lint plan reads a test fixtures dependency's source even without a compile timestamp`() {
        val build = wide(temporary, lenders = listOf("lender"))
        val target = build.target(build.sources.first(), build.content(1))
        val fixture = "lender/src/testFixtures/kotlin/lender/Added.kt"

        val tried = tried(build.lint, target, listOf(fixture))

        assertThat(tried.changing).contains(fixture)
        assertThat(tried.unsaid).isEmpty()
        assertThat(build.lint.reads(target, "unused/src/main/kotlin/unused/Unused.kt")).isFalse()
    }

    @Test
    fun `the typed detekt plan reads an unbuilt class used only by another variant`() {
        val build = wide(temporary, unbuilt = listOf("only"), release = listOf("only/build/classes/kotlin/main"))
        val target = build.target(build.sources.first(), build.content(1))
        val built = "only/build/classes/kotlin/main/only/Added.class"

        val tried = tried(build.detekt, target, listOf(built, "only/src/main/kotlin/only/Added.kt"))

        assertThat(tried.changing).contains(built)
        assertThat(tried.unsaid).isEmpty()
        assertThat(build.detekt.reads(target, "unused/src/main/kotlin/unused/Unused.kt")).isFalse()
    }

    @Test
    fun `typed detekt and lint plans ignore classes added only to another variant's lint model classpath`() {
        val build =
            wide(
                temporary,
                unbuilt = listOf("only"),
                variants = """{"from": "debug", "main": {"Release": {"lacks": [], "has": ["project::only"]}}}""",
            )
        val target = build.target(build.sources.first(), build.content(1))
        val built = "only/build/classes/kotlin/main/only/Added.class"
        val release = { checkNotNull(build.host.build.classpath(build.synced.worktree, "app", "src/main", "Release")).stamp }
        val without = release()

        val changing = listOf(build.detekt, build.lint).flatMap { tried(it, target, listOf(built)).changing }
        build.root.resolve(built).also { it.parent.createDirectories() }.writeText("class")

        assertThat(release()).isNotEqualTo(without)
        assertThat(changing).doesNotContain(built)
    }

    @Test
    fun `class directories in another checkout match any file, otherwise only classpath modules match`() {
        val build = wide(temporary)
        val classpath = checkNotNull(build.host.build.classpath(build.synced.worktree, "app", "src/main"))
        val lent = classpath.copy(entries = classpath.entries + build.synced.base.resolve("elsewhere/lib1/build/classes/kotlin/main"))
        val wiring = build.host.build.wiring(build.synced.worktree)
        val unused = "unused/src/main/kotlin/unused/Unused.kt"

        val reached = listOf(lent, classpath).map { it.reaches(build.root, unused, wiring, emptyList()) }

        assertThat(reached).containsExactly(true, false).inOrder()
    }

    @Test
    fun `root and unsupported files need no other sources except unlinted scripts that depend on sync inputs`() {
        val tool = temporary.resolve("detekt-cli.jar").createFile()
        val jar = temporary.resolve("lint-gradle.jar").createFile()
        val task = """{"name": "detektMain", "typed": true, "checked": true, "sources": [{"path": "src"}]}"""
        val lint = """"lint": {"agp": "9.5.1", "classpath": ["$jar"]}"""
        val top =
            """{"path": ":", "dir": "", "script": "build.gradle",
                "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["$tool"], "tasks": [$task]}, $lint}}"""
        val engine =
            SyncedEngine(
                temporary.resolve("engine"),
                top,
                """{"path": ":app", "dir": "app", "script": "app/build.gradle", "sections": {$lint}}""",
            )
        val root = engine.synced.main
        root.resolve("build.gradle").writeText("// root\n")
        root.resolve("app/src").createDirectories().resolve("B.kt").writeText("class B\n")
        root.resolve("app/build.gradle").writeText("// app\n")
        val detektTools = ScriptedTools<DetektSettings>(kept = 1)
        val lintTools = ScriptedTools<LintSettings>(kept = 1)
        val detekt = DetektAnalyzer(true, SteeredHost(engine.host, SteeredBuild(engine.host.build), detektTools), detektTools)
        val linter = LintAnalyzer(SteeredHost(engine.host, SteeredBuild(engine.host.build), lintTools))
        val buf = BufAnalyzer(engine.host)
        val other = "app/src/B.kt"
        val asked =
            listOf(
                detekt to engine.target("src/Top.kt", "class Top\n"),
                linter to engine.target("src/Top.kt", "class Top\n"),
                linter to engine.target("app/notes.txt", "notes\n"),
                linter to engine.target("app/src/build.gradle.kts", "// a script\n"),
                buf to engine.target("app/item.proto", "syntax = \"proto3\";\n"),
            )

        val reading = asked.map { (analyzer, target) -> analyzer.reads(target, other) }
        val unsaid = asked.flatMap { (analyzer, target) -> tried(analyzer, target, ADDED).unsaid.map { "${analyzer.id} ${target.relPath} $it" } }

        assertThat(reading).containsExactly(false, false, false, true, false).inOrder()
        assertThat(unsaid).isEmpty()
    }
}
