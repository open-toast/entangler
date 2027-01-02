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
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.classpath
import com.toasttab.entangler.analyzer.api.compiled
import com.toasttab.entangler.engine.AnalyzerHost
import com.toasttab.entangler.engine.SYNC_ASKED
import com.toasttab.entangler.engine.WALKED
import com.toasttab.entangler.workspace.GradleProcess
import com.toasttab.entangler.workspace.SyncRunner
import com.toasttab.entangler.workspace.Wirings
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

private const val ROOT = """{"path": ":", "dir": ""}"""

private fun missing(directory: Path, app: String, sources: String = "main", rootProject: String = ROOT): Plan.Skip? {
    val engine = SyncedEngine(directory, rootProject, app)
    engine.host.classpath(engine.target("app/src/$sources/kotlin/A.kt", "class A\n")) { return it }
    return null
}

private fun missingClasspath(directory: Path, app: String): String? =
    missing(directory, app)?.reason

private const val WRITTEN = 1_700_000_000_000L
private const val TREES = 12

private fun tasked(classpath: String, more: String = ""): String =
    """{"path": ":app", "dir": "app", "compiles": ["compileDebugKotlin"], "sources": {"compileDebugKotlin": ["app/src/main/kotlin"]},
        "classpaths": {"compileDebugKotlin": [$classpath]}$more}"""

private fun uncompiled(engine: SyncedEngine): Plan.Skip? {
    engine.host.compiled(engine.target("app/src/main/kotlin/A.kt", "class A\n")) { return it }
    return null
}

class HostTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `reports a git error on classpath lookup when git cannot list builds, not a missing module`() {
        val synced = SyncedRepository(temporary)
        val host = hostOver(synced.home, synced.worktree, git = { _, _ -> null })
        var skipped: Plan.Skip? = null

        run {
            host.classpath(Target(synced.worktree, "app/src/main/kotlin/A.kt", "class A\n")) {
                skipped = it
                return@run
            }
        }

        assertThat(skipped?.code).isEqualTo("git")
        assertThat(skipped?.reason).isEqualTo("git gave no answer about which Gradle builds the checkout has: check again")
    }

    @Test
    fun `explains why a module without Android lint has no classpath`() {
        val reason = missingClasspath(temporary, """{"path": ":app", "dir": "app"}""")

        assertThat(reason).isEqualTo("app does not run Android lint, whose model is where a classpath comes from")
    }

    @Test
    fun `no classpath until a worktree builds the module's lint model`() {
        val app = """{"path": ":app", "dir": "app", "compile": {"models": ["app/build/model/debug"]}, "sections": {"lint": {"agp": "9.5.1"}}}"""

        assertThat(missingClasspath(temporary.resolve("reason"), app))
            .isEqualTo("no worktree has built a lint model that covers app/src/main (the sync named no task that writes one)")
        assertThat(missing(temporary.resolve("tasks"), app)?.tasks).isEmpty()
    }

    @Test
    fun `reports the main lint model task for tests that use that model because they have none of their own`() {
        val compile =
            """"compile": {"models": ["app/build/model/debug"], "writers": ["generateDebugLintModel", "generateDebugUnitTestLintModel"], """ +
                """"libraries": {"behaviorTest": []}}"""
        val app = """{"path": ":app", "dir": "app", $compile, "sections": {"lint": {"agp": "9.5.1"}}}"""

        val suite = missing(temporary.resolve("suite"), app, "behaviorTest")
        val unread = missing(temporary.resolve("unread"), app, "screenshotTest")

        assertThat(suite?.reason)
            .isEqualTo(
                "no worktree has built a lint model that covers app/src/main, which app/src/behaviorTest is analyzed with as no lint " +
                    "model is written for it (:app:generateDebugLintModel writes it)"
            )
        assertThat(suite?.tasks).containsExactly(":app:generateDebugLintModel")
        assertThat(unread?.reason)
            .isEqualTo(
                "no lint model is written for app/src/screenshotTest, and the sync found no compile classpath named for it to " +
                    "analyze it with the model of app/src/main"
            )
        assertThat(unread?.tasks).isEmpty()
    }

    @Test
    fun `if no worktree built the source set's lint model, reports the task sync identified to build it`() {
        val writers =
            listOf(
                "generateDebugAndroidTestLintModel",
                "generateDebugLintModel",
                "generateDebugLintReportModel",
                "generateDebugTestFixturesLintModel",
                "generateDebugUnitTestLintModel",
                "generateReleaseLintModel",
            )
        val compile = """"compile": {"models": ["app/build/model/debug"], "writers": [${writers.joinToString { "\"$it\"" }}]}"""
        val app = """{"path": ":app", "dir": "app", $compile, "sections": {"lint": {"agp": "9.5.1"}}}"""
        val sets = listOf("main", "debug", "test", "testDebug", "androidTest", "androidTestDebug", "testFixtures")

        val named = sets.map { missing(temporary.resolve(it), app, it) }

        assertThat(named.map { it?.tasks?.single() })
            .containsExactly(
                ":app:generateDebugLintModel",
                ":app:generateDebugLintModel",
                ":app:generateDebugUnitTestLintModel",
                ":app:generateDebugUnitTestLintModel",
                ":app:generateDebugAndroidTestLintModel",
                ":app:generateDebugAndroidTestLintModel",
                ":app:generateDebugTestFixturesLintModel",
            )
            .inOrder()
        assertThat(named[4]?.reason).isEqualTo(
            "no worktree has built a lint model that covers app/src/androidTest (:app:generateDebugAndroidTestLintModel writes it)"
        )
    }

    @Test
    fun `returns no alternate or requested classpaths if no worktree has built the module's lint model`() {
        val app = """{"path": ":app", "dir": "app", "compile": {"models": ["app/build/model/debug"]}, "sections": {"lint": {"agp": "9.5.1"}}}"""
        val engine = SyncedEngine(temporary, ROOT, app)
        val checkout = engine.target("app/src/main/kotlin/A.kt", "class A\n").checkout

        assertThat(engine.host.classpath(checkout, "app", "src/main", "release")).isNull()
        assertThat(engine.host.asked(checkout, "app", "src/main")).isEmpty()
    }

    @Test
    fun `lists files under a path once per span and on every request outside a span`() {
        val engine = SyncedEngine(temporary, ROOT, """{"path": ":app", "dir": "app"}""")
        val sources = engine.synced.worktree.root.resolve("app/src/main").createDirectories()
        val first = sources.resolve("kotlin").createDirectories().resolve("A.kt")
        first.writeText("class A\n")
        Files.setLastModifiedTime(first, FileTime.fromMillis(WRITTEN))
        val second = sources.resolve("kotlin/B.kt")
        val build = engine.host.build

        val before = build.written(sources)
        val during =
            SPANS.open().use { span ->
                span.during {
                    val seen = build.written(sources)
                    second.writeText("class B\n")
                    seen + build.written(sources)
                }
            }
        val after = build.written(sources).map { it.first }

        assertThat(before).containsExactly(first to WRITTEN)
        assertThat(during).containsExactly(first to WRITTEN, first to WRITTEN)
        assertThat(after).containsExactly(first, second)
        assertThat(build.written(first)).containsExactly(first to WRITTEN)
        assertThat(build.written(sources.resolve("gone"))).isEmpty()
    }

    @Test
    fun `walks each tree once per span, returns them in request order and fails if any walk fails`() {
        val engine = SyncedEngine(temporary, ROOT, """{"path": ":app", "dir": "app"}""")
        val root = engine.synced.worktree.root
        val trees = (1..TREES).map { root.resolve("lib$it/src").createDirectories() }
        val files = trees.map { tree -> tree.resolve("A.kt").also { it.writeText("class A\n") } }
        val closed = root.resolve("closed/src/inner").createDirectories()
        val build = engine.host.build

        val (walked, counted) =
            SPANS.open().use { span ->
                span.during {
                    build.written(trees + trees.take(1))
                    build.written(trees.reversed())
                } to span.counted(WALKED)
            }
        closed.toFile().setReadable(false)
        val failure = runCatching { build.written(listOf(trees.first(), closed.parent)) }.exceptionOrNull()
        closed.toFile().setReadable(true)

        assertThat(walked.map { found -> found.map { it.first } }).isEqualTo(files.reversed().map(::listOf))
        assertThat(counted).isEqualTo(TREES)
        assertThat(failure).isInstanceOf(UncheckedIOException::class.java)
        assertThat(build.written(listOf(trees.first())).single().map { it.first }).containsExactly(files.first())
    }

    @Test
    fun `reuses the span's source scan to identify code generation inputs`() {
        val engine = SyncedEngine(temporary, ROOT, """{"path": ":app", "dir": "app"}""")
        val root = engine.synced.worktree.root
        val resources = root.resolve("lib/src/main/res").createDirectories()
        val later = FileTime.fromMillis(System.currentTimeMillis() + Duration.ofDays(1).toMillis())
        val latest = FileTime.fromMillis(later.toMillis() + Duration.ofDays(1).toMillis())
        val build = engine.host.build

        val (during, counted) =
            SPANS.open().use { span ->
                span.during {
                    build.written(root.resolve("lib/src"))
                    Files.setLastModifiedTime(resources.resolve("added.xml").also { it.writeText("<a/>") }, later)
                    build.generatedFrom(root.resolve("lib"))
                } to span.counted(WALKED)
            }
        val other = root.resolve("other/src/main/kotlin").createDirectories()
        Files.setLastModifiedTime(other.resolve("values.json").also { it.writeText("{}") }, later)
        Files.setLastModifiedTime(other.resolve("A.kt").also { it.writeText("class A\n") }, latest)

        assertThat(during).isLessThan(later.toMillis())
        assertThat(counted).isEqualTo(1)
        assertThat(build.generatedFrom(root.resolve("other"))).isEqualTo(later.toMillis())
    }

    @Test
    fun `reads analyzer data once per span, counts it by name and rereads it on every request outside a span`() {
        val engine = SyncedEngine(temporary, ROOT, """{"path": ":app", "dir": "app"}""")
        val kept = engine.host.spanned<String, Int>("readings")
        var reads = 0
        val read = { key: String -> key.length + reads++ }

        val before = listOf(kept.get("one", read), kept.get("one", read))
        val (during, counted) =
            SPANS.open().use { span ->
                span.during { listOf(kept.get("one", read), kept.get("one", read), kept.get("three", read)) } to span.counted("readings")
            }
        val after = kept.get("one", read)

        assertThat(before).containsExactly(3, 4).inOrder()
        assertThat(during).containsExactly(5, 5, 8).inOrder()
        assertThat(counted).isEqualTo(2)
        assertThat(after).isEqualTo(7)
    }

    @Test
    fun `suggests syncing when a module has no classpath and its build script changed since sync`() {
        val app =
            """{"path": ":app", "dir": "app", "script": "app/build.gradle.kts", "scriptHash": "0", "compile": {"models": ["app/build/model/debug"]},
                "sections": {"lint": {"agp": "9.5.1"}}}"""
        val engine = SyncedEngine(temporary, ROOT, app)
        engine.synced.worktree.root.resolve("app").createDirectories().resolve("build.gradle.kts").writeText("plugins {}\n")
        val target = engine.target("app/src/main/kotlin/A.kt", "class A\n")

        fun skip(): Plan.Skip? {
            engine.host.classpath(target) { return it }
            return null
        }

        assertThat(skip()?.reason)
            .isEqualTo("a build script changed since the build was synced: what app/src/main compiles against is known once it is synced again")
        assertThat(skip()?.sync).isTrue()
        assertThat(skip()?.tasks).isEmpty()
    }

    @Test
    fun `explains what sync left unresolved and why it won't retry until inputs change`() {
        val app =
            """{"path": ":app", "dir": "app", "script": "app/build.gradle.kts", "scriptHash": "0", "compile": {"models": ["app/build/model/debug"]},
                "sections": {"lint": {"agp": "9.5.1"}}}"""
        val engine = SyncedEngine(temporary, ROOT, app)
        engine.synced.worktree.root.resolve("app").createDirectories().resolve("build.gradle.kts").writeText("plugins {}\n")
        val target = engine.target("app/src/main/kotlin/A.kt", "class A\n")
        val standing =
            "app/build.gradle.kts changed since it was synced, which the sync asked for at 2030-01-01T00:00:00Z left as it is, so " +
                "none is asked for until what a sync reads for it changes"
        val build =
            object : Build by engine.host.build {
                override fun standingSync(checkout: Checkout, relPath: String): String? =
                    standing.takeIf { relPath == target.relPath }
            }
        val host =
            object : Host by engine.host {
                override val build = build
            }

        val unasked = engine.host.build.standingSync(target.checkout, target.relPath)
        val reason = run { host.classpath(target) { return@run it.reason } }.toString()

        assertThat(unasked).isNull()
        assertThat(reason).isEqualTo("what app/src/main compiles against is not known: $standing")
    }

    @Test
    fun `reports the failed sync time, cause and next retry when the module build script has since changed`() {
        val app =
            """{"path": ":app", "dir": "app", "script": "app/build.gradle.kts", "scriptHash": "0", "compile": {"models": ["app/build/model/debug"]},
                "sections": {"lint": {"agp": "9.5.1"}}}"""
        val engine = SyncedEngine(temporary, ROOT, app)
        engine.synced.worktree.root.resolve("app").createDirectories().resolve("build.gradle.kts").writeText("plugins {}\n")
        val target = engine.target("app/src/main/kotlin/A.kt", "class A\n")
        val failed = "failed at 2030-01-01T00:00:00Z (Timeout waiting to lock) and is tried again at 2030-01-01T00:00:15Z"
        val build =
            object : Build by engine.host.build {
                override fun failedSync(checkout: Checkout, relPath: String): String? =
                    failed.takeIf { relPath == target.relPath }
            }
        val host =
            object : Host by engine.host {
                override val build = build
            }

        val reason = run { host.classpath(target) { return@run it.reason } }.toString()

        assertThat(reason)
            .isEqualTo(
                "a build script changed since the build was synced, and the sync of it $failed: " +
                    "what app/src/main compiles against is known once a sync goes through"
            )
    }

    @Test
    fun `withholds the classpath after a build script edit until the lint model is rebuilt`() {
        val app =
            """{"path": ":app", "dir": "app", "script": "app/build.gradle.kts", "scriptHash": "0", "compile": {"models": ["app/build/model/debug"]},
                "sections": {"lint": {"agp": "9.5.1"}}}"""
        val engine = SyncedEngine(temporary, ROOT, app)
        val module = engine.synced.worktree.root.resolve("app")
        val model = module.resolve("build/model/debug").createDirectories()
        val marker = model.resolve("module.xml")
        marker.writeText("""<lint-module type="LIBRARY" bootClassPath="" compileTarget="android-36"/>""")
        model.resolve("debug-artifact-dependencies.xml").writeText("""<dependencies><compile roots=""/></dependencies>""")
        model.resolve("debug-artifact-libraries.xml").writeText("<libraries/>")
        model.resolve("debug.xml").writeText(
            """<variant package="app" minSdkVersion="26" targetSdkVersion="36">
                <sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
                <artifact classOutputs="build/classes" type="MAIN"/>
            </variant>"""
        )
        val script = module.resolve("build.gradle.kts")
        script.writeText("plugins {}\n")
        Files.setLastModifiedTime(marker, FileTime.fromMillis(WRITTEN))
        Files.setLastModifiedTime(script, FileTime.fromMillis(WRITTEN + 60_000))
        val target = engine.target("app/src/main/kotlin/A.kt", "class A\n")

        fun skip(): Plan.Skip? {
            engine.host.classpath(target) { return it }
            return null
        }

        val before = skip()
        Files.setLastModifiedTime(marker, FileTime.fromMillis(WRITTEN + 120_000))
        val after = skip()

        assertThat(before?.reason)
            .isEqualTo("a build script changed since the build was synced: what app/src/main compiles against is known once it is synced again")
        assertThat(before?.sync).isTrue()
        assertThat(after).isNull()
    }

    @Test
    fun `uses the synced compile classpath when there is no lint model`() {
        val jar = temporary.resolve("library.jar").createFile().toRealPath()
        val engine = SyncedEngine(temporary.resolve("engine"), ROOT, tasked("\"$jar\""))

        val classpath = engine.host.compiled(engine.target("app/src/main/kotlin/A.kt", "class A\n")) { error(it.reason) }

        assertThat(classpath.task).isEqualTo("compileDebugKotlin")
        assertThat(classpath.entries).containsExactly(jar)
    }

    @Test
    fun `uses the lint classpath when no synced compile task covers the file`() {
        val engine = SyncedEngine(temporary, ROOT, """{"path": ":app", "dir": "app"}""")

        assertThat(uncompiled(engine)?.reason).isEqualTo("app does not run Android lint, whose model is where a classpath comes from")
    }

    @Test
    fun `requests a sync when an external jar on the compile classpath disappears`() {
        val skip = uncompiled(SyncedEngine(temporary, ROOT, tasked("\"/gone/library.jar\"")))

        assertThat(skip?.reason).isEqualTo("/gone/library.jar is gone, which app/src/main compiles against: sync again")
        assertThat(skip?.sync).isTrue()
    }

    @Test
    fun `reports a missing checkout jar on the compile classpath as unbuilt and names its build task`() {
        val resources = """, "compile": {"resources": {"app/build/r/debug/R.jar": {"task": "generateDebugRFile", "variant": "debug"}}}"""

        val generated = uncompiled(SyncedEngine(temporary.resolve("generated"), ROOT, tasked("\"app/build/r/debug/R.jar\"", resources)))
        val other = uncompiled(SyncedEngine(temporary.resolve("other"), ROOT, tasked("\"app/build/merged/debug/classes.jar\"")))

        assertThat(generated?.reason)
            .isEqualTo("not built here: app/build/r/debug/R.jar, which app/src/main compiles against (:app:generateDebugRFile generates it)")
        assertThat(generated?.tasks).containsExactly(":app:generateDebugRFile")
        assertThat(generated?.sync).isFalse()
        assertThat(other?.reason)
            .isEqualTo(
                "not built here: app/build/merged/debug/classes.jar, which app/src/main compiles against " +
                    "(:app:compileDebugKotlin builds what it compiles against)"
            )
        assertThat(other?.tasks).containsExactly(":app:compileDebugKotlin")
    }

    @Test
    fun `stops using the compile classpath after a build script edit until the next sync`() {
        val engine = SyncedEngine(temporary, ROOT, tasked("", """, "script": "app/build.gradle.kts", "scriptHash": "0""""))
        engine.synced.worktree.root.resolve("app").createDirectories().resolve("build.gradle.kts").writeText("plugins {}\n")

        val skip = uncompiled(engine)

        assertThat(skip?.reason)
            .isEqualTo("a build script changed since the build was synced: what app/src/main compiles against is known once it is synced again")
        assertThat(skip?.sync).isTrue()
    }

    @Test
    fun `a sync holding the Gradle build lock does not count as a running build`() {
        val synced = SyncedRepository(temporary)
        val lock = synced.main.resolve(".gradle/buildOutputCleanup").createDirectories().resolve("buildOutputCleanup.lock")
        lock.writeBytes(heldLock(ProcessHandle.current().pid().toString()))
        val during = mutableListOf<Boolean>()
        var host: AnalyzerHost? = null
        lateinit var wirings: Wirings
        val syncing =
            SyncRunner { command, directory, output, limit, stop ->
                host?.let { during += it.building(synced.worktree) }
                GradleProcess.run(command, directory, output, limit, stop)
            }
        val made = hostOver(synced.home, synced.worktree, syncing) { wirings = it }
        host = made

        val before = made.building(synced.worktree)
        wirings.sync(synced.worktree)

        assertThat(before).isTrue()
        assertThat(during.distinct()).containsExactly(false)
        assertThat(made.building(synced.worktree)).isTrue()
    }

    @Test
    fun `a changed build script triggers sync when a file is deferred but a build lookup alone does not`() {
        val synced = SyncedRepository(temporary)
        lateinit var wirings: Wirings
        val host = hostOver(synced.home, synced.worktree) { wirings = it }
        synced.main.resolve("app/build.gradle").writeText("// changed\n")

        val looked = wirings.outdated(synced.worktree, "app/src/main/kotlin/A.kt").isNotEmpty()
        val before = wirings.underWay()
        val outdated = host.outdated(Target(synced.worktree, "app/src/main/kotlin/A.kt", ""))
        val asked = wirings.underWay()
        wirings.settle(synced.worktree, "app/src/main/kotlin/A.kt", Duration.ofMinutes(2))

        assertThat(looked).isTrue()
        assertThat(before).isEqualTo(0)
        assertThat(outdated).isTrue()
        assertThat(asked).isEqualTo(1)
        assertThat(synced.runs(synced.main)).isEqualTo(2)
        assertThat(host.outdated(Target(synced.worktree, "app/src/main/kotlin/A.kt", ""))).isFalse()
    }

    @Test
    fun `defers read-only analysis after a build script change without requesting a sync`() {
        val synced = SyncedRepository(temporary)
        lateinit var wirings: Wirings
        val host = hostOver(synced.home, synced.worktree) { wirings = it }
        synced.main.resolve("app/build.gradle").writeText("// changed\n")

        val outdated = host.outdated(Target(synced.worktree, "app/src/main/kotlin/A.kt", "", read = true))
        val asked = wirings.underWay()
        val changed = host.outdated(Target(synced.worktree, "app/src/main/kotlin/A.kt", ""))
        val then = wirings.underWay()
        wirings.settle(synced.worktree, "app/src/main/kotlin/A.kt", Duration.ofMinutes(2))

        assertThat(outdated).isTrue()
        assertThat(asked).isEqualTo(0)
        assertThat(changed).isTrue()
        assertThat(then).isEqualTo(1)
        assertThat(synced.runs(synced.main)).isEqualTo(2)
    }

    @Test
    fun `files deferred for the same module request sync once per span and again outside it`() {
        val synced = SyncedRepository(temporary)
        val host = hostOver(synced.home, synced.worktree)
        synced.main.resolve("app/build.gradle").writeText("// changed\n")
        val files = listOf("app/src/main/kotlin/A.kt", "app/src/main/kotlin/B.kt", "app/src/test/kotlin/C.kt")

        val counted =
            SPANS.open().use { span ->
                span.during { repeat(2) { files.forEach { file -> host.outdated(Target(synced.worktree, file, "")) } } }
                span.counted(SYNC_ASKED)
            }
        val next =
            SPANS.open().use { span ->
                span.during { host.outdated(Target(synced.worktree, files.first(), "")) }
                span.counted(SYNC_ASKED)
            }

        assertThat(counted).isEqualTo(1)
        assertThat(next).isEqualTo(1)
    }
}
