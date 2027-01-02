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
import com.toasttab.entangler.analyzer.api.Built
import com.toasttab.entangler.analyzer.api.Held
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.REBUILDING
import com.toasttab.entangler.analyzer.api.ResourceClass
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.detekt.DetektAnalyzer
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.workspace.LOOKED
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.NO_SCRIPT
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.StoredModel
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.time.InstantSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

private const val MODEL =
    """{
  "projects": [
    {"path": ":app", "dir": "app", "classes": ["app/build/classes"], "offers": [["app/build/jar/debug/classes.jar"]], "compiles": ["compileDebugKotlin", "compileDebugTestFixturesKotlin", "compileDebugUnitTestKotlin"], "compile": {"models": ["app/build/model/debug", "app/build/model/debugUnitTest", "app/build/model/debugTestFixtures", "app/build/model/release"]}},
    {"path": ":lib", "dir": "lib", "classes": ["lib/build/classes"], "offers": [["lib/build/jar/debug/classes.jar", "lib/build/jar/debug/R.jar"]],
     "compile": {"models": ["lib/build/model/debug"]}},
    {"path": ":plain", "dir": "plain", "classes": ["plain/build/classes"], "offers": [["plain/build/libs/plain.jar"]]},
    {"path": ":extra", "dir": "extra", "classes": ["extra/build/classes"], "offers": [["extra/build/libs/extra.jar"]]}
  ]
}"""

private const val COMPILED = 1_700_000_000_000L
private const val MAIN_VARIANT =
    """<sourceProviders><sourceProvider javaDirectories="src/main/java:src/main/kotlin"/></sourceProviders>
       <artifact classOutputs="build/classes" type="MAIN"/>"""

private val LATER = Duration.ofMinutes(1)

private val AT_REST = InstantSource { Instant.now().plus(LATER) }
private const val FIXTURES = ":@@:app::debug::testFixtures"

private class Checkout(
    private val directory: Path,
    libraries: String = "",
    compiles: String = "",
    generates: String = "",
    lib: String = "",
    more: String = "",
    used: String = "",
    plain: String = ""
) {
    val root: Path = directory.resolve("module-models").createDirectories().toRealPath()
    val worktree = Worktree(SPANS, root, Repo(root, Unwatched))
    val added: Path = file("external/added.jar", COMPILED)
    val shipped: Path = file("external/later/lint.jar", COMPILED)
    val model =
        MODEL
            .replace(""""compile": {"models": ["app/""", """"compile": {$libraries"models": ["app/""")
            .replace(""""compileDebugUnitTestKotlin"]""", """"compileDebugUnitTestKotlin"$compiles], "generates": [$generates]$more""")
            .replace(""""compile": {"models": ["lib/""", """$lib"compile": {$used"models": ["lib/""")
            .replace(""""offers": [["plain/build/libs/plain.jar"]]""", """"offers": [["plain/build/libs/plain.jar"]]$plain""")
            .replace("ADDED", added.toString())
            .replace("SHIPPED", shipped.toString())
    val wiring =
        Wiring(
            SPANS,
            listOf(WiringReader(builtIn.parsers).build("", StoredModel.read(model)!!)),
            emptyList(),
            builtIn,
            { NO_SCRIPT },
        ) { Instant.EPOCH }
    val external: Path = file("external/external.jar", COMPILED)
    val packaged: Path = file("external/packaged/R.jar", COMPILED)
    var preferred = emptyList<String>()
    var time: Instant = Instant.ofEpochMilli(COMPILED)
    val models = ModuleModels(SPANS, Duration.ZERO, Runnable::run, ::monotonic, { time }, { preferred }) { wiring }

    init {
        model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/java:src/main/kotlin:src/debug/kotlin:/elsewhere/generated"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
        )
        file("app/build/classes/META-INF/app.kotlin_module", COMPILED)
        file("lib/build/classes/META-INF/lib.kotlin_module", COMPILED)
        file("lib/build/jar/debug/classes.jar", COMPILED + 1_000)
        file("lib/build/jar/debug/R.jar", COMPILED + 1_000)
        file("plain/build/classes/META-INF/plain.kotlin_module", COMPILED)
        file("plain/build/libs/plain.jar", COMPILED + 1_000)
        file("extra/build/classes/META-INF/extra.kotlin_module", COMPILED)
        file("extra/build/libs/extra.jar", COMPILED + 1_000)
    }

    fun model(
        name: String,
        variant: String,
        module: String = "app",
        of: String = "debug",
        roots: String = ":@@:lib::debug,:@@:plain::debug,external",
        type: String = "LIBRARY",
        more: String = "",
        libraries: String = "",
    ) {
        val model = root.resolve("$module/build/model/$name").createDirectories()
        model.resolve("module.xml").writeText("""<lint-module type="$type" bootClassPath="" compileTarget="android-36"/>""")
        model.resolve("$of-artifact-dependencies.xml").writeText("""<dependencies><compile roots="$roots"/></dependencies>""")
        model.resolve("$of-artifact-libraries.xml").writeText(
            """<libraries>
              <library name=":@@:app::debug" project=":app"/>
              <library name=":@@:app::packaged" jars="$packaged"/>
              <library name=":@@:lib::debug" project=":lib"/>
              <library name=":@@:plain::debug" project=":plain"/>
              <library name="external" jars="$external"/>
              <library name="unused" jars="${root.resolve("external/unused.jar")}"/>
              <library name="ships checks" folder="${root.resolve("external/ships")}" lintJar="lint.jar" externalAnnotations="annotations.zip"/>
              <library name="ships none" folder="${root.resolve("external/plain")}" lintJar="lint.jar"/>
              <library name="annotated" folder="${root.resolve("external/annotated")}" externalAnnotations="annotations.zip"/>
              <library name="bare" folder="${root.resolve("external/bare")}" externalAnnotations="annotations.zip"/>
              $libraries
            </libraries>"""
        )
        model.resolve("$of.xml").writeText("""<variant package="app" minSdkVersion="26" targetSdkVersion="36" $more>$variant</variant>""")
    }

    fun file(relPath: String, modified: Long): Path =
        root.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText("")
            Files.setLastModifiedTime(it, FileTime.fromMillis(modified))
        }

    fun tested(vararg libraries: String) {
        model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/></testSourceProviders><artifact type="UNIT_TEST"/>""",
            roots = libraries.joinToString(","),
            libraries = libraries.joinToString("") { """<library name="$it" jars="${root.resolve("gone/$it.jar")}"/>""" },
        )
        model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/></testFixturesSourceProviders>
               <artifact classOutputs="build/out/debugTestFixtures/classes" type="TEST_FIXTURES"/>""",
        )
    }

    fun other(name: String = "other"): Path {
        val other = directory.resolve("module-models-$name").createDirectories().toRealPath()
        other.resolve(".git").createDirectories()
        root.resolve(".git/worktrees/$name").createDirectories().resolve("gitdir").writeText("$other/.git\n")
        return other
    }

    fun rewired(model: String = this.model): Wiring =
        Wiring(
            SPANS,
            listOf(WiringReader(builtIn.parsers).build("", StoredModel.read(model)!!)),
            emptyList(),
            builtIn,
            { NO_SCRIPT },
        ) { Instant.EPOCH }

    fun find(sources: String): ModuleClasspath? =
        models.find(worktree, "app", sources)

    fun find(): ModuleClasspath =
        find("src/main")!!

    fun entries(): List<String> =
        find().entries.map { root.relativize(it).toString() }
}

private class Resolving(
    @Volatile var wiring: Wiring
) {
    val span = SPANS.open()
    val begun = CountDownLatch(1)
    val asked = CountDownLatch(1)
    val held = CountDownLatch(1)
    private val resolver = ThreadLocal<AtomicInteger>()
    private val asker = ThreadLocal<Boolean>()

    fun models(): ModuleModels =
        ModuleModels(SPANS, Duration.ofHours(1), ::resolve, ::monotonic, InstantSource.system(), { emptyList() }) {
            val current = wiring
            if (asker.get() == true) {
                asked.countDown()
            }
            if (resolver.get()?.incrementAndGet() == HELD_CALL) {
                begun.countDown()
                held.await()
            }
            current
        }

    fun <T> asking(block: () -> T): T {
        asker.set(true)
        return block()
    }

    private fun resolve(task: Runnable) {
        val resolving =
            Thread {
                resolver.set(AtomicInteger())
                span.during(task::run)
            }
        resolving.start()
    }
}

private const val HELD_CALL = 2

private fun looked(block: () -> Unit): Int =
    SPANS.open().use { span ->
        span.during(block)
        span.counted(LOOKED)
    }

class ModuleModelsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `uses the module's build jars on the classpath`() {
        val checkout = Checkout(temporary)

        assertThat(checkout.entries())
            .containsExactly(
                "lib/build/jar/debug/classes.jar",
                "lib/build/jar/debug/R.jar",
                "plain/build/libs/plain.jar",
                "external/external.jar",
                "app/build/classes",
            )
            .inOrder()
        assertThat(checkout.find().friends.map { checkout.root.relativize(it).toString() }).containsExactly("app/build/classes")
    }

    @Test
    fun `reads the module type, input manifests and merged manifest path from the lint model`() {
        val library = Checkout(temporary.resolve("library"))
        val application = Checkout(temporary.resolve("application"))
        val manifests = "src/main/AndroidManifest.xml:src/debug/AndroidManifest.xml:/elsewhere/AndroidManifest.xml"
        application.model(
            "debug",
            """<sourceProviders><sourceProvider manifests="$manifests" javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
            type = "APP",
            more = """mergedManifest="build/merged/AndroidManifest.xml"""",
        )

        val built = application.find().manifest!!

        assertThat(library.find().library).isTrue()
        assertThat(library.find().manifest!!.sources).containsExactly("src/main/AndroidManifest.xml")
        assertThat(library.find().manifest!!.merged).isNull()
        assertThat(application.find().library).isFalse()
        assertThat(built.sources).containsExactly("src/main/AndroidManifest.xml", "src/debug/AndroidManifest.xml").inOrder()
        assertThat(built.merged).isEqualTo(application.root.resolve("app/build/merged/AndroidManifest.xml"))
        assertThat(built.root).isEqualTo(application.root)
    }

    @Test
    fun `a plain JVM library in the lint model is non-Android and has no manifest`() {
        val plain = Checkout(temporary)
        plain.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
            type = "JAVA_LIBRARY",
        )

        assertThat(plain.find().android).isFalse()
        assertThat(plain.find().manifest).isNull()
    }

    @Test
    fun `puts synced libraries first on the classpath for a build script newer than the model`() {
        val checkout =
            Checkout(temporary, """"libraries": {"main": ["project::plain", "project::extra", "ADDED", "/gone/missing.jar"], "test": []}, """)

        assertThat(checkout.entries().take(2)).containsExactly("extra/build/libs/extra.jar", "external/added.jar").inOrder()
        assertThat(checkout.entries()).containsAtLeast("external/external.jar", "app/build/classes")
        assertThat(checkout.entries().none { it.endsWith("missing.jar") }).isTrue()
    }

    @Test
    fun `adds test fixtures found during sync to the classpath from the build output directory`() {
        val checkout = Checkout(temporary, """"libraries": {"main": ["fixtures::extra", "fixtures::plain"], "test": []}, """)
        checkout.file("extra/build/classesTestFixtures/Fixture.class", COMPILED)

        assertThat(checkout.entries()).contains("extra/build/classesTestFixtures")
        assertThat(checkout.entries().none { it.startsWith("plain/build/classesTestFixtures") }).isTrue()
    }

    @Test
    fun `without a lint model, sources use their own module's compiled test fixtures for the variant`() {
        val checkout = Checkout(temporary, """"libraries": {"behaviorTest": ["fixtures::app"]}, """)
        checkout.tested()
        val sources = checkout.root.resolve("app/src/testFixtures/kotlin").createDirectories()

        val before = checkout.find("src/behaviorTest")!!
        val classes = checkout.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED).parent
        checkout.file("app/build/out/releaseTestFixtures/classes/Fixture.class", COMPILED)
        val after = checkout.find("src/behaviorTest")!!

        val fixtures = Unbuilt("app", "debug test fixtures", listOf(sources), ":app:compileDebugTestFixturesKotlin", "")
        assertThat(before.unbuilt).containsExactly(fixtures)
        assertThat(after.unbuilt).isEmpty()
        assertThat(after.entries.filter { it.startsWith(checkout.root.resolve("app/build/out")) }).containsExactly(classes)
        assertThat(checkout.find().unbuilt).isEmpty()
    }

    @Test
    fun `uses compile task friends for internal access when no lint model covers the source set`() {
        fun friends(name: String, more: String): List<String> {
            val checkout = Checkout(temporary.resolve(name), """"libraries": {"behaviorTest": ["fixtures::app"]}, """, more = more)
            checkout.tested()
            checkout.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED)
            return checkout.find("src/behaviorTest")!!.friends.map { checkout.root.relativize(it).toString() }
        }
        val offered = """, "fixtures": [["app/build/jar/debugTestFixtures/fixtures.jar"]]"""
        val main = "app/build/jar/debug/classes.jar"
        val fixtures = "app/build/jar/debugTestFixtures/fixtures.jar"

        val both = friends("both", """, "friends": {"compileDebugBehaviorTestKotlin": ["$main", "$fixtures"]}$offered""")
        val mainOnly = friends("mainOnly", """, "friends": {"compileDebugBehaviorTestKotlin": ["$main"]}$offered""")
        val fixturesOnly =
            friends("fixturesOnly", """, "friends": {"compileDebugBehaviorTestKotlin": ["app/build/out/debugTestFixtures/classes"]}""")
        val neither =
            friends("neither", """, "friends": {"compileDebugBehaviorTestKotlin": [], "compileDebugUnitTestKotlin": ["$main"]}$offered""")
        val unsynced = friends("unsynced", offered)

        assertThat(both).containsExactly("app/build/classes", "app/build/out/debugTestFixtures/classes").inOrder()
        assertThat(mainOnly).containsExactly("app/build/classes")
        assertThat(fixturesOnly).containsExactly("app/build/out/debugTestFixtures/classes")
        assertThat(neither).isEmpty()
        assertThat(unsynced).containsExactly("app/build/classes")
    }

    @Test
    fun `unit tests can access internal test fixtures when the compile task lists them as friends`() {
        val named = """, "friends": {"compileDebugUnitTestKotlin": ["app/build/classes", "app/build/out/debugTestFixtures/classes"]}"""
        val checkout = Checkout(temporary.resolve("checkout"), more = named)
        checkout.tested(FIXTURES)
        val fixtures = checkout.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED).parent
        val before = Checkout(temporary.resolve("before"))
        before.tested(FIXTURES)
        before.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED)

        val friends = checkout.find("src/test")!!.friends

        assertThat(friends).containsExactly(checkout.root.resolve("app/build/classes"), fixtures).inOrder()
        assertThat(before.find("src/test")!!.friends).containsExactly(before.root.resolve("app/build/classes"))
        assertThat(checkout.find("src/test")!!.identity).isNotEqualTo(before.find("src/test")!!.identity)
    }

    @Test
    fun `uses module resource roots for synced resource tasks and adds dependency roots for transitive ones`() {
        fun resources(transitive: Boolean): List<ResourceClass> {
            val task = """"task": "generateDebugRFile", "variant": "debug""""
            val own = """"resources": {"app/build/r/debug/R.jar": {$task, "transitive": $transitive}}, """
            val used = """"resources": {"lib/build/jar/debug/R.jar": {$task}}, """
            val checkout = Checkout(temporary.resolve("$transitive"), own, used = used)
            checkout.model(
                "debug",
                """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin" resDirectories="src/main/res:src/debug/res"/></sourceProviders>
                   <artifact classOutputs="build/classes:build/r/debug/R.jar" type="MAIN"/>""",
            )
            checkout.file("app/build/r/debug/R.jar", COMPILED)
            checkout.root.resolve("app/src/main/res").createDirectories()
            checkout.root.resolve("lib/src/main/res").createDirectories()
            return checkout.find().resources.map { generated ->
                val sources = generated.set.sources.map { Path.of(checkout.root.relativize(it).toString()) }
                generated.copy(set = generated.set.copy(sources = sources), jar = checkout.root.relativize(generated.jar))
            }
        }
        val app = Unbuilt("app", "debug resource class", listOf(Path.of("app/src/main/res")), ":app:generateDebugRFile", "")
        val lib = Unbuilt("lib", "debug resource class", listOf(Path.of("lib/src/main/res")), ":lib:generateDebugRFile", "")
        val used = ResourceClass(lib, Path.of("lib/build/jar/debug/R.jar"))

        assertThat(resources(false)).containsExactly(used, ResourceClass(app, Path.of("app/build/r/debug/R.jar")))
        assertThat(resources(true))
            .containsExactly(used, ResourceClass(app.copy(sources = lib.sources + app.sources), Path.of("app/build/r/debug/R.jar")))
    }

    @Test
    fun `rebuilding a resource class changes the compiler session key`() {
        val checkout = Checkout(temporary, """"resources": {"app/build/r/debug/R.jar": {"task": "generateDebugRFile", "variant": "debug"}}, """)
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes:build/r/debug/R.jar" type="MAIN"/>""",
        )
        checkout.file("app/build/r/debug/R.jar", COMPILED)

        val before = checkout.find()
        checkout.file("app/build/r/debug/R.jar", COMPILED + 5_000)
        val after = checkout.find()

        assertThat(after.identity).isNotEqualTo(before.identity)
    }

    private fun usingJvmFixtures(): Checkout {
        val compiles = """"compiles": ["compileKotlin", "compileTestFixturesKotlin"]"""
        val checkout = Checkout(temporary, plain = """, $compiles, "fixtures": [["plain/build/libs/plain-test-fixtures.jar"]]""")
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/></testSourceProviders><artifact type="UNIT_TEST"/>""",
            roots = ":@@:plain::debug,:@@:plain::testFixtures",
            libraries = """<library name=":@@:plain::testFixtures" project=":plain"/>""",
        )
        return checkout
    }

    @Test
    fun `uses compiled JVM test fixtures when the lint model names only the project`() {
        val checkout = usingJvmFixtures()
        val sources = checkout.root.resolve("plain/src/testFixtures/kotlin").createDirectories()

        val before = checkout.find("src/test")!!
        val classes = checkout.file("plain/build/classesTestFixtures/Fixture.class", COMPILED).parent
        val after = checkout.find("src/test")!!

        val fixtures = Unbuilt("plain", "test fixtures", listOf(sources), ":plain:compileTestFixturesKotlin", "")
        assertThat(before.unbuilt.filter { it.module == "plain" }).containsExactly(fixtures)
        assertThat(before.entries).doesNotContain(classes)
        assertThat(after.unbuilt.filter { it.module == "plain" }).isEmpty()
        assertThat(after.entries).contains(classes)
        assertThat(after.entries).contains(checkout.root.resolve("plain/build/libs/plain.jar"))
    }

    @Test
    fun `uses the JVM test fixtures jar when the compiled classes are missing`() {
        val checkout = usingJvmFixtures()

        val jar = checkout.file("plain/build/libs/plain-test-fixtures.jar", COMPILED)
        val tests = checkout.find("src/test")!!

        assertThat(tests.unbuilt.filter { it.module == "plain" }).isEmpty()
        assertThat(tests.entries).contains(jar)
    }

    @Test
    fun `uses the test fixtures jar's timestamp as the latest possible compile time`() {
        val checkout = usingJvmFixtures()
        checkout.file("plain/build/libs/plain-test-fixtures.jar", COMPILED + 3_000)

        val tests = checkout.find("src/test")!!

        assertThat(
            tests.built.filter {
                it.set.classes == "test fixtures"
            }.map { it.set.module to it.compiled }
        ).containsExactly("plain" to COMPILED + 3_000)
        assertThat(tests.unsure.filter { "test fixtures" in it })
            .containsExactly(
                "cannot tell whether the test fixtures of plain are behind their sources, as no sync read what they are compiled from"
            )
    }

    @Test
    fun `without a lint model, a source set uses its own classes or is reported unbuilt if they are missing`() {
        val checkout =
            Checkout(temporary.resolve("checkout"), """"libraries": {"behaviorTest": []}, """, """, "compileDebugBehaviorTestJavaWithJavac"""")
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val sources = checkout.root.resolve("app/src/behaviorTest").createDirectories()

        val before = checkout.find("src/behaviorTest")!!
        val classes =
            checkout.file(
                "app/build/kotlinc/debugBehaviorTest/compileDebugBehaviorTestKotlin/classes/Generated.class",
                COMPILED
            ).parent
        val after = checkout.find("src/behaviorTest")!!

        val named = Unbuilt("app", "debugBehaviorTest classes", listOf(sources), ":app:compileDebugBehaviorTestJavaWithJavac", "")
        assertThat(before.unbuilt).containsExactly(named)
        assertThat(after.unbuilt).isEmpty()
        assertThat(after.entries).contains(classes)
        assertThat(Checkout(temporary.resolve("other"), """"libraries": {"behaviorTest": []}, """).find("src/behaviorTest")!!.unbuilt).isEmpty()
    }

    @Test
    fun `without a lint model, uses java and kotlin source roots when the file path matches its package`() {
        val checkout = Checkout(temporary, """"libraries": {"behaviorTest": []}, """, """, "compileDebugBehaviorTestKotlin"""")
        val kotlin = checkout.root.resolve("app/src/behaviorTest/kotlin").createDirectories()
        val java = checkout.root.resolve("app/src/behaviorTest/java").createDirectories()
        checkout.root.resolve("app/src/behaviorTest/effects").createDirectories()
        val set = checkout.root.resolve("app/src/behaviorTest")

        val suite = checkout.find("src/behaviorTest")!!

        assertThat(suite.sources).containsAtLeast(java, kotlin)
        assertThat(suite.sources).doesNotContain(set)
        assertThat(suite.unbuilt.single { it.classes == "debugBehaviorTest classes" }.sources).containsExactly(java, kotlin).inOrder()
        assertThat(suite.facts.tests.unit).containsAtLeast(java, kotlin)
        assertThat(suite.assumed)
            .isEqualTo(
                "The sources of app/src/behaviorTest are taken to be in its java and kotlin directories: the build was synced before a " +
                    "sync read where a source set keeps them."
            )
        assertThat(checkout.find().assumed).isNull()
    }

    @Test
    fun `uses synced compile task source directories of any name when no lint model covers the source set`() {
        val read = listOf("app/src/behaviorTest/scenarios", "app/build/made/suite", "/elsewhere/shared").joinToString { "\"$it\"" }
        val sources = """, "sources": {"compileDebugBehaviorTestKotlin": [$read]}"""
        val checkout = Checkout(temporary, """"libraries": {"behaviorTest": []}, """, """, "compileDebugBehaviorTestKotlin"""", more = sources)
        val scenarios = checkout.root.resolve("app/src/behaviorTest/scenarios").createDirectories()
        val kotlin = checkout.root.resolve("app/src/behaviorTest/kotlin").createDirectories()
        val made = checkout.root.resolve("app/build/made/suite")

        val suite = checkout.find("src/behaviorTest")!!

        assertThat(suite.sources).containsAtLeast(scenarios, made)
        assertThat(suite.sources).doesNotContain(kotlin)
        assertThat(suite.sources.none { it.startsWith("/elsewhere") }).isTrue()
        assertThat(suite.unbuilt.single { it.classes == "debugBehaviorTest classes" }.sources).containsExactly(scenarios)
        assertThat(suite.assumed).isNull()
    }

    @Test
    fun `marks an unbuilt source set without lint coverage as generated if sync found a generator`() {
        val libraries = """"libraries": {"behaviorTest": []}, """
        val compiles = """, "compileDebugBehaviorTestJavaWithJavac""""
        val main =
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>"""

        fun generated(name: String, generates: String): List<Boolean> {
            val checkout = Checkout(temporary.resolve(name), libraries, compiles, generates)
            checkout.model("debug", main)
            checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
            checkout.root.resolve("app/src/behaviorTest").createDirectories()
            return checkout.find("src/behaviorTest")!!.unbuilt.map { it.generated }
        }

        assertThat(generated("ksp", """"kspDebugBehaviorTestKotlin"""")).containsExactly(true)
        assertThat(generated("kapt", """"kaptGenerateStubsDebugKotlin", "kaptDebugBehaviorTestKotlin"""")).containsExactly(true)
        assertThat(generated("others", """"kspDebugKotlin", "kspDebugUnitTestKotlin", "kspReleaseBehaviorTestKotlin""""))
            .containsExactly(false)
        assertThat(generated("none", "")).containsExactly(false)
    }

    @Test
    fun `marks unbuilt unit tests and test fixtures as generated if sync found a generator`() {
        fun generated(name: String, generates: String): Map<String, Boolean> {
            val checkout = Checkout(temporary.resolve(name), generates = generates)
            checkout.tested(FIXTURES)
            return checkout.find("src/test")!!.unbuilt.associate { it.classes to it.generated }
        }

        assertThat(generated("tests", """"kspDebugUnitTestKotlin", "kspDebugKotlin""""))
            .containsExactly("debug unit tests", true, "debug test fixtures", false)
        assertThat(generated("fixtures", """"kaptDebugTestFixturesKotlin", "kspReleaseUnitTestKotlin""""))
            .containsExactly("debug unit tests", false, "debug test fixtures", true)
    }

    @Test
    fun `marks source sets with code generation whether built or unbuilt, but never marks main sources`() {
        val checkout =
            Checkout(temporary.resolve("checkout"), generates = """"kspDebugUnitTestKotlin", "kaptDebugTestFixturesKotlin", "kspDebugKotlin"""")
        checkout.tested()
        checkout.root.resolve("app/src/test/kotlin").createDirectories()

        val unbuilt = checkout.find("src/test")!!
        checkout.file("app/build/kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes/Test.class", COMPILED)
        val built = checkout.find("src/test")!!

        val tests =
            Unbuilt("app", "debug unit tests", listOf(checkout.root.resolve("app/src/test/kotlin")), ":app:compileDebugUnitTestKotlin", "", true)
        assertThat(unbuilt.generates).isEqualTo(tests)
        assertThat(built.generates).isEqualTo(tests)
        assertThat(checkout.find("src/testFixtures")!!.generates?.classes).isEqualTo("debug test fixtures")
        assertThat(checkout.find().generates).isNull()
        assertThat(Checkout(temporary.resolve("main"), generates = """"kspDebugKotlin"""").also { it.tested() }.find("src/test")!!.generates)
            .isNull()
    }

    @Test
    fun `flags code generation in a built source set missing from the lint model`() {
        val checkout =
            Checkout(
                temporary,
                """"libraries": {"behaviorTest": []}, """,
                """, "compileDebugBehaviorTestJavaWithJavac"""",
                """"kspDebugBehaviorTestKotlin""""
            )
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val sources = checkout.root.resolve("app/src/behaviorTest").createDirectories()
        checkout.file("app/build/kotlinc/debugBehaviorTest/compileDebugBehaviorTestKotlin/classes/Generated.class", COMPILED)

        val found = checkout.find("src/behaviorTest")!!

        assertThat(found.unbuilt).isEmpty()
        assertThat(found.generates)
            .isEqualTo(Unbuilt("app", "debugBehaviorTest classes", listOf(sources), ":app:compileDebugBehaviorTestJavaWithJavac", "", true))
    }

    @Test
    fun `main classes count as unbuilt if their directory is empty and the task has sources`() {
        val written = """, "outputs": {"compileDebugKotlin": "app/build/classes"}, "sources": {"compileDebugKotlin": ["app/src/main/kotlin"]}"""
        val checkout = Checkout(temporary, more = written)
        val classes = checkout.root.resolve("app/build/classes")
        val other = checkout.other()
        other.resolve("app/build/classes").createDirectories().resolve("Main.class").writeText("")

        val without = checkout.find("src/main")!!
        checkout.file("app/src/main/kotlin/app/A.kt", COMPILED)
        checkout.time += Duration.ofMinutes(1)
        checkout.models.reread(checkout.worktree, "app", "src/main", null)
        val compiling = checkout.find("src/main")!!

        assertThat(without.entries).contains(classes)
        assertThat(without.unbuilt).isEmpty()
        assertThat(compiling.unbuilt.map { "${it.named} (${it.task})" }).containsExactly("the debug classes of app (:app:compileDebugKotlin)")
        assertThat(compiling.entries.filter { it.startsWith(other) }).isEmpty()
    }

    @Test
    fun `does not mark unbuilt main classes as generated`() {
        val checkout = Checkout(temporary, generates = """"kspDebugKotlin"""")
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders><artifact type="MAIN"/>"""
        )

        val unbuilt = checkout.find("src/main")!!.unbuilt

        assertThat(unbuilt.map { it.classes to it.generated }).containsExactly("debug classes" to false)
    }

    @Test
    fun `without lint coverage, prefers the compile tasks' variant main model over the local one`() {
        val checkout = Checkout(temporary, """"libraries": {"behaviorTest": []}, """, """, "compileDebugBehaviorTestJavaWithJavac"""")
        val main = """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>"""
        checkout.model("debug", """$main<artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""")
        val model = checkout.root.resolve("app/build/model/debug")
        val elsewhere = checkout.other().resolve("app/build/model/debug").createDirectories()
        model.listDirectoryEntries().forEach { Files.move(it, elsewhere.resolve(it.fileName.toString())) }
        checkout.model(
            "release",
            """$main<artifact classOutputs="build/kotlinc/release/compileReleaseKotlin/classes" type="MAIN"/>""",
            of = "release"
        )
        checkout.file("app/build/kotlinc/release/compileReleaseKotlin/classes/Main.class", COMPILED)
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val classes =
            checkout.file(
                "app/build/kotlinc/debugBehaviorTest/compileDebugBehaviorTestKotlin/classes/Generated.class",
                COMPILED
            ).parent

        val found = checkout.find("src/behaviorTest")!!

        assertThat(found.entries).contains(classes)
        assertThat(found.unbuilt).isEmpty()
    }

    @Test
    fun `reports the classpath source and how many entries exist`() {
        val checkout = Checkout(temporary)
        val found = checkout.find()

        val described = found.described { it != checkout.external }

        assertThat(described).startsWith("${checkout.root.resolve("app/build/model/debug")} debug, 0 of 0 boot and ")
        assertThat(described).contains("${found.entries.size - 1} of ${found.entries.size} entries there, stamp ")
    }

    @Test
    fun `finds local test fixtures using the module output path from another worktree's main model`() {
        val checkout = Checkout(temporary, """"libraries": {"behaviorTest": ["fixtures::app"]}, """)
        val main = """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>"""
        checkout.model("debug", """$main<artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""")
        val model = checkout.root.resolve("app/build/model/debug")
        val elsewhere = checkout.other().resolve("app/build/model/debug").createDirectories()
        model.listDirectoryEntries().forEach { Files.move(it, elsewhere.resolve(it.fileName.toString())) }
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val classes = checkout.file("app/build/kotlinc/debugTestFixtures/compileDebugTestFixturesKotlin/classes/Fixture.class", COMPILED).parent

        val found = checkout.find("src/behaviorTest")!!

        assertThat(found.entries).contains(classes)
        assertThat(found.unbuilt).isEmpty()
    }

    @Test
    fun `fixtures compile against a dependency sync found only for them`() {
        val checkout = Checkout(temporary, """"libraries": {"testFixtures": ["project::extra"]}, """)
        checkout.tested()
        val extra = checkout.root.resolve("extra/build/libs/extra.jar")

        assertThat(checkout.find("src/testFixtures")!!.entries).contains(extra)
        assertThat(checkout.find().entries).doesNotContain(extra)
    }

    @Test
    fun `finds synced fixtures beside main classes in the directory named for their compile task`() {
        val checkout = Checkout(temporary, """"libraries": {"behaviorTest": ["fixtures::app"]}, """)
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/Main.class", COMPILED)
        val classes = checkout.file("app/build/kotlinc/debugTestFixtures/compileDebugTestFixturesKotlin/classes/Fixture.class", COMPILED).parent

        val found = checkout.find("src/behaviorTest")!!

        assertThat(found.entries).contains(classes)
        assertThat(found.unbuilt).isEmpty()
    }

    @Test
    fun `uses local fixture classes and newer sources when the test fixture jar is missing`() {
        val checkout = Checkout(temporary)
        checkout.tested(FIXTURES)
        val classes = checkout.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED).parent
        Files.setLastModifiedTime(classes, FileTime.fromMillis(COMPILED))
        checkout.file("app/src/testFixtures/kotlin/Old.kt", COMPILED - 1_000)
        val written = checkout.file("app/src/testFixtures/kotlin/New.kt", COMPILED + 1_000)

        val test = checkout.find("src/test")!!

        assertThat(test.entries).contains(classes)
        assertThat(test.stale).containsExactly(written)
        assertThat(test.unbuilt.map { it.classes }).containsExactly("debug unit tests")
    }

    @Test
    fun `reports sources, Kotlin compile task and compilation time for modules on the classpath`() {
        val checkout = Checkout(temporary, lib = """"compiles": ["compileDebugKotlin", "compileDebugJavaWithJavac"], """)
        val sources = checkout.root.resolve("lib/src/main/kotlin").createDirectories()
        checkout.file("lib/src/main/kotlin/lib/Legacy.java", COMPILED)

        val jars = checkout.find().built
        checkout.file("lib/build/classes/META-INF/lib.kotlin_module", COMPILED + 5_000)
        Files.delete(checkout.root.resolve("plain/build/libs/plain.jar"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF/plain.kotlin_module"))
        val classes = checkout.find().built

        val lib = Unbuilt("lib", "debug classes", listOf(sources), ":lib:compileDebugKotlin", "")
        assertThat(jars.flatMap { it.held })
            .containsExactly(
                Held(checkout.root.resolve("lib/build/jar/debug/classes.jar"), COMPILED + 1_000, null),
                Held(checkout.root.resolve("lib/build/jar/debug/R.jar"), COMPILED + 1_000, null),
                Held(checkout.root.resolve("plain/build/libs/plain.jar"), COMPILED + 1_000, null),
            )
            .inOrder()
        assertThat(classes.flatMap { it.held }).containsExactly(Held(checkout.root.resolve("lib/build/classes"), COMPILED + 5_000, null))
        assertThat(jars.map { it.copy(held = emptyList()) })
            .containsExactly(
                Built(lib, COMPILED + 1_000, checkout.root),
                Built(
                    Unbuilt("plain", "classes", emptyList(), null, ""),
                    COMPILED + 1_000,
                    checkout.root
                )
            )
            .inOrder()
        assertThat(classes.map { it.copy(held = emptyList()) }).containsExactly(Built(lib, COMPILED + 5_000, checkout.root))
    }

    @Test
    fun `uses class file timestamps for the module's compile time when the Kotlin compiler marker is missing`() {
        val checkout = Checkout(temporary)
        Files.delete(checkout.root.resolve("plain/build/libs/plain.jar"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF/plain.kotlin_module"))
        checkout.file("plain/build/classes/plain/Old.class", COMPILED + 2_000)
        checkout.file("plain/build/classes/plain/New.class", COMPILED + 7_000)

        val plain = checkout.find().built.filter { it.set.module == "plain" }

        assertThat(plain.map { listOf(it.compiled, it.oldest) }).containsExactly(listOf(COMPILED + 7_000, COMPILED + 2_000))
    }

    @Test
    fun `test classpaths track compile times for main classes, test fixtures and projects with missing jars`() {
        val checkout = Checkout(temporary)
        checkout.tested(FIXTURES, ":@@:extra::debug")
        checkout.file("app/build/out/debugTestFixtures/classes/META-INF/app_debugTestFixtures.kotlin_module", COMPILED + 2_000)
        val main = checkout.root.resolve("app/src/main/kotlin").createDirectories()
        val fixtures = checkout.root.resolve("app/src/testFixtures/kotlin").createDirectories()

        val built = checkout.find("src/test")!!.built

        assertThat(built.flatMap { it.held }.map { it.path })
            .containsExactly(checkout.root.resolve("extra/build/libs/extra.jar"))
        assertThat(built.map { it.copy(held = emptyList()) })
            .containsExactly(
                Built(Unbuilt("app", "debug classes", listOf(main), ":app:compileDebugKotlin", ""), COMPILED, checkout.root),
                Built(
                    Unbuilt("app", "debug test fixtures", listOf(fixtures), ":app:compileDebugTestFixturesKotlin", ""),
                    COMPILED + 2_000,
                    checkout.root
                ),
                Built(Unbuilt("extra", "classes", emptyList(), null, ""), COMPILED + 1_000, checkout.root),
            )
            .inOrder()
    }

    @Test
    fun `leaves the compile time unknown for undated classes`() {
        val checkout = Checkout(temporary)
        checkout.tested(FIXTURES)
        checkout.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED)
        Files.delete(checkout.root.resolve("app/build/classes/META-INF/app.kotlin_module"))

        assertThat(checkout.find("src/test")!!.built).isEmpty()
    }

    @Test
    fun `reports each source set whose classes lack a compile time for comparison with sources`() {
        val checkout = Checkout(temporary)
        checkout.tested(FIXTURES)
        checkout.file("app/build/out/debugTestFixtures/classes/Fixture.class", COMPILED)
        Files.delete(checkout.root.resolve("app/build/classes/META-INF/app.kotlin_module"))
        val before = checkout.find("src/test")!!

        checkout.file("app/build/classes/META-INF/app.kotlin_module", COMPILED)
        val after = checkout.find("src/test")!!

        assertThat(before.unsure)
            .containsExactly(
                "cannot tell whether the debug classes of app are behind their sources, as nothing says when they were compiled",
                "cannot tell whether the debug test fixtures of app are behind their sources, as nothing says when they were compiled",
            )
            .inOrder()
        assertThat(after.unsure)
            .containsExactly(
                "cannot tell whether the debug test fixtures of app are behind their sources, as nothing says when they were compiled"
            )
        assertThat(after.stamp).isNotEqualTo(before.stamp)
    }

    @Test
    fun `cannot check a lint classpath module's classes if neither sync nor lint models identify its sources`() {
        val bare = Checkout(temporary.resolve("bare"))
        val read =
            Checkout(
                temporary.resolve("read"),
                plain =
                """, "compiles": ["compileKotlin"], "sources": {"compileKotlin": ["plain/src/main/kotlin"]},
                   "builders": {"plain/build/libs/plain.jar": ":plain:jar"}""",
            )
        read.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders><artifact classOutputs="build/classes" type="MAIN"/>""",
            module = "lib",
        )

        assertThat(bare.find().unsure)
            .containsExactly(
                "cannot tell whether the classes of lib are behind their sources, as no sync read what they are compiled from",
                "cannot tell whether the classes of plain are behind their sources, as no sync read what they are compiled from",
            )
            .inOrder()
        assertThat(read.find().unsure).isEmpty()
        assertThat(read.find().built.map { it.inputs }).containsExactly(null, listOf(read.root.resolve("plain/src/main"))).inOrder()
    }

    @Test
    fun `an empty class directory with no compile task from sync has no known compile time`() {
        val checkout = Checkout(temporary.resolve("checkout"))
        Files.delete(checkout.root.resolve("plain/build/libs/plain.jar"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF/plain.kotlin_module"))
        val empty =
            Checkout(
                temporary.resolve("empty"),
                plain = """, "sources": {"compileKotlin": ["plain/src/main/kotlin"]}, "outputs": {"compileKotlin": "plain/build/classes"}""",
            )
        Files.delete(empty.root.resolve("plain/build/libs/plain.jar"))
        Files.delete(empty.root.resolve("plain/build/classes/META-INF/plain.kotlin_module"))

        assertThat(checkout.find().unsure)
            .contains("cannot tell whether the classes of plain are behind their sources, as nothing says when they were compiled")
        assertThat(empty.find().unsure.filter { "plain" in it }).isEmpty()
    }

    @Test
    fun `uses the newest project jar in the lint model for compile time and excludes the module's own main jar`() {
        val checkout = Checkout(temporary)
        val fixtures = checkout.file("external/lib-fixtures.jar", COMPILED + 3_000)
        val whole = checkout.file("external/extra.jar", COMPILED + 4_000)
        val sources = checkout.root.resolve("lib/src/testFixtures/kotlin").createDirectories()
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
            roots = ":@@:lib::debug::testFixtures,:@@:extra,:@@:app::packaged",
            libraries =
            """<library name=":@@:lib::debug::testFixtures" jars="$fixtures"/>
               <library name=":@@:extra" jars="$whole:${checkout.external}"/>""",
        )

        assertThat(checkout.find().built)
            .containsExactly(
                Built(
                    Unbuilt("lib", "debug test fixtures", listOf(sources), null, ""),
                    COMPILED + 3_000,
                    checkout.root,
                    held = listOf(Held(fixtures, COMPILED + 3_000, null)),
                ),
                Built(
                    Unbuilt("extra", "classes", emptyList(), null, ""),
                    COMPILED + 4_000,
                    checkout.root,
                    held = listOf(Held(whole, COMPILED + 4_000, null), Held(checkout.external, COMPILED, null)),
                ),
            )
            .inOrder()
    }

    @Test
    fun `attributes test fixtures to the worktree that compiled them`() {
        val checkout = Checkout(temporary)
        val other = checkout.other()
        checkout.tested(FIXTURES)
        val marker = other.resolve("app/build/out/debugTestFixtures/classes/META-INF").createDirectories().resolve("fixtures.kotlin_module")
        marker.writeText("")
        Files.setLastModifiedTime(marker, FileTime.fromMillis(COMPILED + 2_000))

        val built = checkout.find("src/test")!!.built

        assertThat(built.map { Triple(it.set.classes, it.compiled, it.root) })
            .containsExactly(Triple("debug classes", COMPILED, checkout.root), Triple("debug test fixtures", COMPILED + 2_000, other))
            .inOrder()
    }

    @Test
    fun `prefers another worktree's model with all jars present over a newer one missing a jar`() {
        val checkout = Checkout(temporary)
        val model = checkout.root.resolve("app/build/model/debug")
        val whole = checkout.other("whole").resolve("app/build/model/debug")
        val broken = checkout.other("broken").resolve("app/build/model/debug")
        listOf(whole, broken).forEach { copy ->
            copy.createDirectories()
            model.listDirectoryEntries().forEach { Files.copy(it, copy.resolve(it.fileName.toString())) }
        }
        val libraries = broken.resolve("debug-artifact-libraries.xml")
        libraries.writeText(libraries.readText().replace(checkout.external.toString(), "/gone/external.jar"))
        Files.setLastModifiedTime(whole.resolve("module.xml"), FileTime.fromMillis(COMPILED))
        Files.setLastModifiedTime(broken.resolve("module.xml"), FileTime.fromMillis(COMPILED + 5_000))
        model.listDirectoryEntries().forEach(Files::delete)

        assertThat(checkout.find().entries).contains(checkout.external)
    }

    @Test
    fun `uses another worktree's fixture build and differing sources when fixtures are unbuilt locally`() {
        val checkout = Checkout(temporary)
        val other = checkout.other()
        checkout.tested(FIXTURES)
        val classes = other.resolve("app/build/out/debugTestFixtures/classes").createDirectories()
        classes.resolve("Fixture.class").writeText("")
        Files.setLastModifiedTime(classes, FileTime.fromMillis(COMPILED))
        checkout.file("app/src/testFixtures/kotlin/Same.kt", COMPILED + 1_000)
        other.resolve("app/src/testFixtures/kotlin").createDirectories().resolve("Same.kt").writeText("")
        val changed = checkout.file("app/src/testFixtures/kotlin/Changed.kt", COMPILED + 1_000)
        other.resolve("app/src/testFixtures/kotlin/Changed.kt").writeText("class Changed")
        val added = checkout.file("app/src/testFixtures/kotlin/Added.kt", COMPILED + 1_000)

        val test = checkout.find("src/test")!!

        assertThat(test.entries).contains(classes)
        assertThat(test.stale).containsExactly(added, changed).inOrder()

        Files.setLastModifiedTime(changed, FileTime.fromMillis(COMPILED + 5_000))
        assertThat(checkout.find("src/test")!!.identity).isNotEqualTo(test.identity)
    }

    @Test
    fun `if only another variant has fixtures built, reports unbuilt fixtures and the requested compile task`() {
        val checkout = Checkout(temporary)
        checkout.tested(FIXTURES)
        val release = checkout.file("app/build/out/releaseTestFixtures/classes/Fixture.class", COMPILED).parent

        val test = checkout.find("src/test")!!

        assertThat(test.entries).doesNotContain(release)
        assertThat(test.unbuilt.map { it.classes to it.builder }).contains("debug test fixtures" to ":app:compileDebugTestFixturesKotlin")
    }

    @Test
    fun `reports sources and the synced compile task for test fixtures no worktree has built`() {
        val checkout = Checkout(temporary)
        checkout.tested(FIXTURES, ":@@:plain::testFixtures")
        val sources = checkout.root.resolve("app/src/testFixtures/kotlin").createDirectories()

        val unbuilt = checkout.find("src/test")!!.unbuilt

        assertThat(unbuilt).containsExactly(
            Unbuilt("app", "debug unit tests", emptyList(), ":app:compileDebugUnitTestKotlin", ""),
            Unbuilt("app", "debug test fixtures", listOf(sources), ":app:compileDebugTestFixturesKotlin", ""),
            Unbuilt("plain", "test fixtures", emptyList(), null, "")
        )
    }

    @Test
    fun `uses the project's available jar or reports it unbuilt when the expected jar is missing`() {
        val checkout = Checkout(temporary)
        checkout.tested(":@@:extra::debug", ":@@:absent::debug", ":@@:app::debug")

        val test = checkout.find("src/test")!!

        assertThat(test.entries).contains(checkout.root.resolve("extra/build/libs/extra.jar"))
        assertThat(test.uses).containsAtLeast("extra", "absent")
        assertThat(test.unbuilt.map { it.module to it.classes }).containsExactly("app" to "debug unit tests", "absent" to "debug classes")
    }

    @Test
    fun `the next request uses the synced classpath even if the cache is fresh`() {
        val before = Checkout(temporary.resolve("before"))
        val after = Checkout(temporary.resolve("after"), """"libraries": {"main": ["ADDED"], "test": []}, """)
        var wiring = before.wiring
        val models = ModuleModels(SPANS, Duration.ofHours(1), Runnable::run, ::monotonic, InstantSource.system(), { emptyList() }) { wiring }
        val unsynced = models.find(before.worktree, "app", "src/main")!!.entries
        wiring =
            Wiring(
                SPANS,
                listOf(
                    WiringReader(builtIn.parsers)
                        .build("", StoredModel.read(after.model.replace(after.added.toString(), before.added.toString()))!!)
                ),
                emptyList(),
                builtIn,
                { NO_SCRIPT }
            ) { Instant.EPOCH }

        val synced = models.find(before.worktree, "app", "src/main")!!.entries

        assertThat(unsynced).doesNotContain(before.added)
        assertThat(synced).contains(before.added)
    }

    @Test
    @Timeout(60)
    fun `a request reuses the sync's in-progress classpath resolution`() {
        val checkout = Checkout(temporary)
        val resolving = Resolving(checkout.wiring)
        val models = resolving.models()
        models.find(checkout.worktree, "app", "src/main")
        resolving.wiring = checkout.rewired()

        models.synced(checkout.worktree)
        resolving.begun.await()
        val asked = CompletableFuture.supplyAsync { resolving.asking { looked { models.find(checkout.worktree, "app", "src/main") } } }
        resolving.asked.await()
        resolving.held.countDown()

        assertThat(asked.join()).isEqualTo(0)
        assertThat(resolving.span.counted(LOOKED)).isEqualTo(1)
    }

    @Test
    @Timeout(60)
    fun `resolves the classpath again if sync started resolving it before the worktree's wiring changed`() {
        val before = Checkout(temporary.resolve("before"))
        val after = Checkout(temporary.resolve("after"), """"libraries": {"main": ["ADDED"], "test": []}, """)
        val resolving = Resolving(before.wiring)
        val models = resolving.models()
        models.find(before.worktree, "app", "src/main")
        resolving.wiring = before.rewired()
        models.synced(before.worktree)
        resolving.begun.await()

        resolving.wiring = before.rewired(after.model.replace(after.added.toString(), before.added.toString()))
        val asked = CompletableFuture.supplyAsync { resolving.asking { models.find(before.worktree, "app", "src/main")!!.entries } }
        resolving.asked.await()
        resolving.held.countDown()

        assertThat(asked.join()).contains(before.added)
    }

    @Test
    fun `sync resolves only classpaths requested in the last half hour`() {
        val checkout = Checkout(temporary)
        var wiring = checkout.wiring
        var now = Duration.ZERO
        val later = mutableListOf<Runnable>()
        val models = ModuleModels(SPANS, Duration.ofHours(1), later::add, { now }, AT_REST, { emptyList() }) { wiring }
        models.find(checkout.worktree, "app", "src/main")
        now += Duration.ofMinutes(31)
        wiring = checkout.rewired()

        models.synced(checkout.worktree)
        val unused = looked { later.toList().forEach(Runnable::run) }
        val first = looked { models.find(checkout.worktree, "app", "src/main") }
        now += Duration.ofMinutes(29)
        wiring = checkout.rewired()
        models.synced(checkout.worktree)
        val resolved = looked { later.toList().forEach(Runnable::run) }
        val second = looked { models.find(checkout.worktree, "app", "src/main") }

        assertThat(listOf(unused, first, resolved, second)).containsExactly(0, 1, 1, 0).inOrder()
    }

    @Test
    fun `sync revisits only worktrees in the same repository with prior classpath requests`() {
        val checkout = Checkout(temporary.resolve("checkout"))
        val other = Checkout(temporary.resolve("other"))
        val linked = Worktree(SPANS, checkout.root, Repo(checkout.root, Unwatched))
        val wirings = mapOf(checkout.worktree to checkout.wiring, linked to checkout.wiring, other.worktree to other.wiring)
        val looked = mutableListOf<Worktree>()
        val models =
            ModuleModels(SPANS, Duration.ofHours(1), Runnable::run, ::monotonic, InstantSource.system(), { emptyList() }) {
                looked += it
                wirings.getValue(it)
            }
        wirings.keys.forEach { models.find(it, "app", "src/main") }
        looked.clear()

        models.synced(checkout.worktree)

        assertThat(looked).containsExactly(checkout.worktree, linked)
    }

    @Test
    fun `refreshes requested classpaths only when the worktree's wiring changes`() {
        val checkout = Checkout(temporary)
        var wiring = checkout.wiring
        val models = ModuleModels(SPANS, Duration.ofHours(1), Runnable::run, ::monotonic, AT_REST, { emptyList() }) { wiring }
        models.find(checkout.worktree, "app", "src/main")

        val same = looked { models.wired(checkout.worktree, wiring) }
        wiring = checkout.rewired()
        val another = looked { models.wired(checkout.worktree, wiring) }
        val again = looked { models.wired(checkout.worktree, wiring) }
        val asked = looked { models.find(checkout.worktree, "app", "src/main") }

        assertThat(listOf(same, another, again, asked)).containsExactly(0, 1, 0, 0).inOrder()
    }

    @Test
    fun `the next classpath read includes classes written after the sync refresh`() {
        val checkout = Checkout(temporary)
        var wiring = checkout.wiring
        val models = ModuleModels(SPANS, Duration.ofHours(1), Runnable::run, ::monotonic, InstantSource.system(), { emptyList() }) { wiring }
        val before = models.find(checkout.worktree, "app", "src/main")!!
        wiring = checkout.rewired()
        models.synced(checkout.worktree)
        val synced = models.find(checkout.worktree, "app", "src/main")!!

        checkout.file("app/build/classes/app/deep/Added.class", COMPILED)
        models.reread(checkout.worktree, "app", "src/main", null)
        val read = models.find(checkout.worktree, "app", "src/main")!!

        assertThat(synced.identity).isEqualTo(before.identity)
        assertThat(synced.classes.current()).isFalse()
        assertThat(read.identity).isNotEqualTo(synced.identity)
        assertThat(read.classes.current()).isTrue()
    }

    @Test
    fun `includes existing lint checks from the model and checks found by sync since then`() {
        val modeled = Checkout(temporary.resolve("modeled"))
        modeled.file("external/ships/lint.jar", COMPILED)
        val synced = Checkout(temporary.resolve("synced"), """"libraries": {"main": ["lint:SHIPPED", "lint:/gone/lint.jar"], "test": []}, """)
        synced.file("external/ships/lint.jar", COMPILED)

        assertThat(modeled.find().checks.map { modeled.root.relativize(it).toString() }).containsExactly("external/ships/lint.jar")
        assertThat(synced.find().checks.map { synced.root.relativize(it).toString() })
            .containsExactly("external/ships/lint.jar", "external/later/lint.jar")
            .inOrder()
        assertThat(synced.entries().none { it.endsWith("lint.jar") }).isTrue()
    }

    @Test
    fun `source sets without a lint model use synced dependencies and the main classpath`() {
        val checkout = Checkout(temporary, """"libraries": {"screenshotTest": ["project::extra", "ADDED"]}, """)

        val found = checkout.find("src/screenshotTestDebug")!!
        val entries = found.entries.map { checkout.root.relativize(it).toString() }

        assertThat(entries.take(2)).containsExactly("extra/build/libs/extra.jar", "external/added.jar").inOrder()
        assertThat(entries).containsAtLeast("external/external.jar", "app/build/classes")
        assertThat(found.modeled).isFalse()
        assertThat(found.test).isTrue()
        assertThat(found.sources.map { checkout.root.relativize(it).toString() }).contains("app/src/screenshotTestDebug")
        assertThat(checkout.find().modeled).isTrue()
        assertThat(checkout.find("src/androidTest")).isNull()
    }

    @Test
    fun `only test sources use the module's compiled unit tests`() {
        val checkout = Checkout(temporary)
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.model("debugUnitTest", """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin"/></testSourceProviders>""")
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/META-INF/app.kotlin_module", COMPILED)
        checkout.file("app/build/kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes/META-INF/app_debugUnitTest.kotlin_module", COMPILED)

        val tests = checkout.find("src/test")!!
        val compiled = "app/build/kotlinc/debugUnitTest/compileDebugUnitTestKotlin/classes"

        assertThat(tests.entries.map { checkout.root.relativize(it).toString() }).contains(compiled)
        assertThat(tests.friends.map { checkout.root.relativize(it).toString() }).contains(compiled)
        assertThat(checkout.entries()).doesNotContain(compiled)
    }

    @Test
    fun `a missing lint model invalidates the cached classpath on the very next request`() {
        val checkout = Checkout(temporary, """"libraries": {"screenshotTest": ["project::extra", "ADDED"]}, """)
        var now = Duration.ZERO
        val later = mutableListOf<Runnable>()
        val models = ModuleModels(SPANS, Duration.ofSeconds(1), later::add, { now }, InstantSource.system(), { emptyList() }) { checkout.wiring }
        assertThat(models.find(checkout.worktree, "app", "src/screenshotTestDebug")).isNotNull()
        assertThat(models.find(checkout.worktree, "app", "src/main")).isNotNull()

        checkout.root.resolve("app/build/model/debug").toFile().deleteRecursively()
        val lately = models.find(checkout.worktree, "app", "src/screenshotTestDebug")
        now += Duration.ofSeconds(2)
        val longAgo = models.find(checkout.worktree, "app", "src/main")

        assertThat(lately).isNull()
        assertThat(longAgo).isNull()
    }

    @Test
    fun `the next request picks up a rebuilt lint model's classpath even after a recent lookup`() {
        val answers =
            REFRESHERS.mapIndexed { index, refresher ->
                val checkout = Checkout(temporary.resolve("$index"))
                var now = Duration.ZERO
                val settled = Instant.now().plus(LATER)
                val models =
                    ModuleModels(
                        SPANS,
                        Duration.ofSeconds(1),
                        refresher(mutableListOf()),
                        { now },
                        { settled },
                        { emptyList() },
                    ) { checkout.wiring }
                val uses = { models.find(checkout.worktree, "app", "src/main")!!.uses }
                val first = uses()
                checkout.model("debug", MAIN_VARIANT, roots = ":@@:lib::debug,external")
                val lately = uses()
                now += Duration.ofSeconds(2)
                checkout.model("debug", MAIN_VARIANT, roots = "external")
                listOf(first, lately, uses())
            }

        assertThat(answers.distinct()).containsExactly(listOf(listOf("lib", "plain"), listOf("lib"), emptyList<String>()))
    }

    @Test
    fun `rechecks the classpath on request only while the lint model is too new to detect another write`() {
        val checkout = Checkout(temporary)
        var time = Instant.now()
        val models = ModuleModels(SPANS, Duration.ofHours(1), Runnable::run, ::monotonic, { time }, { emptyList() }) { checkout.wiring }
        val found = mutableListOf(models.find(checkout.worktree, "app", "src/main"))
        val find = { found += models.find(checkout.worktree, "app", "src/main") }

        val lately = looked(find)
        time += LATER
        val settling = looked(find)
        val settled = looked(find)

        assertThat(listOf(lately, settling, settled)).containsExactly(1, 1, 0).inOrder()
        assertThat(found.map { it!!.stamp }.distinct()).hasSize(1)
    }

    @Test
    fun `uses the rewritten lint model's source directories even if the marker timestamp stays the same`() {
        val checkout = Checkout(temporary)
        val models = ModuleModels(SPANS, Duration.ofHours(1), Runnable::run, ::monotonic, AT_REST, { emptyList() }) { checkout.wiring }
        val marker = checkout.root.resolve("app/build/model/debug/module.xml")
        val written = Files.getLastModifiedTime(marker)
        val before = listOf("src/main", "src/moved").map { models.find(checkout.worktree, "app", it) != null }

        checkout.model("debug", MAIN_VARIANT.replace("src/main/java:src/main/kotlin", "src/moved/kotlin"))
        Files.setLastModifiedTime(marker, written)
        val after = listOf("src/main", "src/moved").map { models.find(checkout.worktree, "app", it) != null }

        assertThat(before).containsExactly(true, false).inOrder()
        assertThat(after).containsExactly(false, true).inOrder()
    }

    @Test
    fun `finds sources as soon as a build writes their missing model`() {
        val checkout = Checkout(temporary)
        assertThat(checkout.find("src/test")).isNull()

        checkout.model("debugUnitTest", """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin"/></testSourceProviders>""")

        assertThat(checkout.find("src/test")).isNotNull()
    }

    @Test
    fun `uses class directories when the module was compiled after its jar`() {
        val checkout = Checkout(temporary)
        checkout.file("lib/build/classes/META-INF/lib.kotlin_module", COMPILED + 5_000)

        val entries = checkout.entries()

        assertThat(entries).contains("lib/build/classes")
        assertThat(entries).doesNotContain("lib/build/jar/debug/classes.jar")
        assertThat(entries).contains("plain/build/libs/plain.jar")
    }

    @Test
    fun `uses class directories for a module without jars`() {
        val checkout = Checkout(temporary)
        Files.delete(checkout.root.resolve("lib/build/jar/debug/classes.jar"))

        assertThat(checkout.entries().first()).isEqualTo("lib/build/classes")
    }

    @Test
    fun `the classpath stays the same when nothing is rebuilt`() {
        val checkout = Checkout(temporary)

        assertThat(checkout.find()).isSameInstanceAs(checkout.find())
    }

    @Test
    fun `rebuilding a jar changes the compiler session key`() {
        val checkout = Checkout(temporary)
        val before = checkout.find()
        checkout.file("lib/build/jar/debug/R.jar", COMPILED + 9_000)

        val after = checkout.find()

        assertThat(after.entries).isEqualTo(before.entries)
        assertThat(after.identity).isNotEqualTo(before.identity)
    }

    @Test
    fun `recompiling the module changes the compiler session key`() {
        val checkout = Checkout(temporary)
        val before = checkout.find()
        checkout.file("app/build/classes/META-INF/app.kotlin_module", COMPILED + 9_000)

        assertThat(checkout.find().identity).isNotEqualTo(before.identity)
    }

    @Test
    fun `deleting, rewriting or adding a class in a module package changes the compiler session key`() {
        val checkout = Checkout(temporary)
        val gone = checkout.file("app/build/classes/app/deep/Gone.class", COMPILED)
        checkout.file("app/build/classes/app/deep/Kept.class", COMPILED)
        val compiled = checkout.find()

        Files.delete(gone)
        val deleted = checkout.find()
        checkout.file("app/build/classes/app/deep/Kept.class", COMPILED + 9_000)
        val rewritten = checkout.find()
        checkout.file("app/build/classes/app/deep/Added.class", COMPILED)
        val added = checkout.find()

        assertThat(listOf(compiled, deleted, rewritten, added).map { it.identity }.distinct()).hasSize(4)
        assertThat(listOf(compiled, deleted, rewritten, added).map { it.entries }.distinct()).hasSize(1)
        assertThat(checkout.find()).isSameInstanceAs(added)
        assertThat(added.classes.current()).isTrue()
        assertThat(compiled.classes.current()).isFalse()
    }

    @Test
    fun `rereading a classpath long after its class directories were written keeps the session key`() {
        val checkout = Checkout(temporary)
        val written = checkout.find()

        checkout.time = Instant.now().plusSeconds(60)
        val settled = checkout.find()

        assertThat(settled.identity).isEqualTo(written.identity)
        assertThat(settled.classes).isNotEqualTo(written.classes)
        assertThat(settled.classes.current()).isTrue()
        assertThat(checkout.find()).isSameInstanceAs(settled)
    }

    @Test
    fun `rebuilding a source set without two classes changes the session key even without a lint model`() {
        val checkout = Checkout(temporary, """"libraries": {"behaviorTest": []}, """, """, "compileDebugBehaviorTestKotlin"""")
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/kotlinc/debug/compileDebugKotlin/classes" type="MAIN"/>""",
        )
        checkout.file("app/build/kotlinc/debug/compileDebugKotlin/classes/META-INF/app.kotlin_module", COMPILED)
        val suite = "app/build/kotlinc/debugBehaviorTest/compileDebugBehaviorTestKotlin/classes"
        checkout.file("$suite/META-INF/app_debugBehaviorTest.kotlin_module", COMPILED + 1_000)
        checkout.file("$suite/app/age/KeptTestKt.class", COMPILED + 1_000)
        val workflow = checkout.file("$suite/app/age/CameraWorkflowTestKt.class", COMPILED + 1_000)
        val scan = checkout.file("$suite/app/age/ScanTestKt.class", COMPILED + 1_000)
        val before = checkout.find("src/behaviorTest")!!

        Files.delete(workflow)
        Files.delete(scan)
        checkout.file("$suite/META-INF/app_debugBehaviorTest.kotlin_module", COMPILED + 9_000)
        val after = checkout.find("src/behaviorTest")!!

        assertThat(before.entries).contains(checkout.root.resolve(suite))
        assertThat(after.entries).isEqualTo(before.entries)
        assertThat(after.identity).isNotEqualTo(before.identity)
    }

    @Test
    fun `deleting a dependency module's class changes the compiler session key for each variant`() {
        val checkout = Checkout(temporary, """"apart": {"from": "debug", "main": {"Release": {"lacks": [], "has": ["project::extra"]}}}, """)
        Files.delete(checkout.root.resolve("lib/build/jar/debug/classes.jar"))
        Files.delete(checkout.root.resolve("extra/build/libs/extra.jar"))
        val offered = checkout.file("lib/build/classes/lib/deep/Gone.class", COMPILED)
        val gained = checkout.file("extra/build/classes/extra/deep/Gone.class", COMPILED)
        val usual = checkout.find()
        val release = checkout.models.of(checkout.worktree, "app", "src/main", "release")!!

        Files.delete(offered)
        val without = checkout.find()
        val still = checkout.models.of(checkout.worktree, "app", "src/main", "release")!!
        Files.delete(gained)
        val last = checkout.models.of(checkout.worktree, "app", "src/main", "release")!!

        assertThat(usual.entries).contains(checkout.root.resolve("lib/build/classes"))
        assertThat(release.entries).contains(checkout.root.resolve("extra/build/classes"))
        assertThat(without.identity).isNotEqualTo(usual.identity)
        assertThat(listOf(release, still, last).map { it.identity }.distinct()).hasSize(3)
        assertThat(checkout.find()).isSameInstanceAs(without)
    }

    @Test
    fun `lints sources for each requested variant using its lint model when available`() {
        val checkout = Checkout(temporary)
        val models = checkout.root.resolve("app/build/model")

        fun asked(vararg variants: String): List<Path> {
            checkout.preferred = variants.toList()
            return checkout.models.asked(checkout.worktree, "app", "src/main").map { it.origin }
        }
        val unwritten = asked("Release")
        checkout.model(
            "release",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin:src/release/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN"/>""",
        )

        assertThat(unwritten).containsExactly(models.resolve("debug"))
        assertThat(asked("Release")).containsExactly(models.resolve("release"))
        assertThat(asked("Debug", "Release", "Staging")).containsExactly(models.resolve("debug"), models.resolve("release")).inOrder()
        assertThat(asked()).isEmpty()
        assertThat(checkout.find().origin).isEqualTo(models.resolve("debug"))
    }

    @Test
    fun `builds the other variant's classpath by removing and adding dependencies based on sync results`() {
        val checkout =
            Checkout(
                temporary,
                """"libraries": {"main": ["ADDED"], "test": []}, "apart": {"from": "debug", "main": {"Release":
                {"lacks": ["library:external", "library:lib:added", "project::plain", "ADDED"], "has": ["project::extra", "SHIPPED"]}}}, """,
            )
        val usual = checkout.find()

        val release = checkout.models.of(checkout.worktree, "app", "src/main", "release")!!

        assertThat(checkout.entries()).containsAtLeast("external/added.jar", "plain/build/libs/plain.jar", "external/external.jar")
        assertThat(release.entries.map { checkout.root.relativize(it).toString() })
            .containsExactly(
                "extra/build/libs/extra.jar",
                "external/later/lint.jar",
                "lib/build/jar/debug/classes.jar",
                "lib/build/jar/debug/R.jar",
                "app/build/classes",
            )
            .inOrder()
        assertThat(release.variant).isEqualTo("release")
        assertThat(release.friends).isEqualTo(usual.friends)
        assertThat(release.identity).isNotEqualTo(usual.identity)
        assertThat(checkout.models.of(checkout.worktree, "app", "src/main", "release")!!.stamp).isEqualTo(release.stamp)
    }

    @Test
    fun `no variant classpath without synced differences, for unshared sources or if a jar is missing`() {
        val apart = """"apart": {"from": "debug", "main": {"Release": {"lacks": ["library:external"], "has": []}}}, """

        fun of(checkout: Checkout, sources: String = "src/main", variant: String = "Release"): ModuleClasspath? =
            checkout.models.of(checkout.worktree, "app", sources, variant)
        val told = Checkout(temporary.resolve("told"), apart)
        told.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>"""
        )

        assertThat(of(told)).isNotNull()
        assertThat(of(Checkout(temporary.resolve("untold")))).isNull()
        assertThat(of(told, variant = "Staging")).isNull()
        assertThat(of(told, sources = "src/debug")).isNull()
        assertThat(of(told, sources = "src/test")).isNull()
        assertThat(of(Checkout(temporary.resolve("staging"), apart.replace(""""from": "debug"""", """"from": "staging"""")))).isNull()
        assertThat(of(Checkout(temporary.resolve("missing"), apart.replace(""""has": []""", """"has": ["/gone/missing.jar"]""")))).isNull()
    }

    @Test
    fun `uses synced unit test differences for the other variant's test classpath`() {
        val checkout =
            Checkout(temporary, """"apart": {"from": "debug", "test": {"Release": {"lacks": ["project::plain"], "has": []}}}, """)
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>"""
        )

        val release = checkout.models.of(checkout.worktree, "app", "src/test", "Release")!!

        assertThat(release.test).isTrue()
        assertThat(release.entries.map { checkout.root.relativize(it).toString() }).doesNotContain("plain/build/libs/plain.jar")
        assertThat(release.entries).contains(checkout.external)
        assertThat(checkout.models.of(checkout.worktree, "app", "src/main", "Release")).isNull()
    }

    @Test
    fun `a model covers only its listed source directories`() {
        val checkout = Checkout(temporary)

        assertThat(checkout.find("src/debug")).isNotNull()
        assertThat(checkout.find("src/test")).isNull()
        assertThat(checkout.find("src/testFixtures")).isNull()
        assertThat(checkout.find("elsewhere")).isNull()
    }

    @Test
    fun `test sources use their declared model and see the module's main classes`() {
        val checkout = Checkout(temporary)
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin:src/sharedTest/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>"""
        )

        val test = checkout.find("src/test")!!

        assertThat(test.test).isTrue()
        assertThat(checkout.find().test).isFalse()
        assertThat(test.origin).isEqualTo(checkout.root.resolve("app/build/model/debugUnitTest"))
        assertThat(test.friends).containsExactly(checkout.root.resolve("app/build/classes"))
        assertThat(checkout.find("src/sharedTest")).isNotNull()
    }

    @Test
    fun `test fixtures aren't test sources and see their own compiled classes`() {
        val checkout = Checkout(temporary)
        checkout.model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/></testFixturesSourceProviders>
               <artifact classOutputs="build/fixtures:build/missing" type="TEST_FIXTURES"/>""",
        )
        checkout.file("app/build/fixtures/META-INF/app_fixtures.kotlin_module", COMPILED)

        val fixtures = checkout.find("src/testFixtures")!!
        val friends = fixtures.friends.map { checkout.root.relativize(it).toString() }

        assertThat(fixtures.test).isFalse()
        assertThat(friends).containsExactly("app/build/classes", "app/build/fixtures").inOrder()
        assertThat(fixtures.entries.takeLast(2)).isEqualTo(fixtures.friends)

        checkout.file("app/build/fixtures/META-INF/app_fixtures.kotlin_module", COMPILED + 9_000)
        assertThat(checkout.find("src/testFixtures")!!.identity).isNotEqualTo(fixtures.identity)
    }

    @Test
    fun `uses the source kind from the matching model`() {
        val checkout = Checkout(temporary)
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/>
               <sourceProvider javaDirectories="src/androidTest/kotlin" androidTest="true"/>
               <sourceProvider javaDirectories="src/sharedTest/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>""",
        )
        checkout.model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/></testFixturesSourceProviders>
               <artifact classOutputs="build/fixtures" type="TEST_FIXTURES"/>""",
        )

        val kinds = listOf("main", "test", "androidTest", "sharedTest", "testFixtures").map { checkout.find("src/$it")!!.facts.kind }

        assertThat(kinds)
            .containsExactly(
                SourceKind.MAIN,
                SourceKind.UNIT_TESTS,
                SourceKind.INSTRUMENTATION_TESTS,
                SourceKind.UNKNOWN_TEST,
                SourceKind.TEST_FIXTURES,
            )
            .inOrder()
    }

    @Test
    fun `groups the model's test and fixture directories by source type`() {
        val checkout = Checkout(temporary)
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/java:src/test/kotlin" unitTest="true"/>
               <sourceProvider javaDirectories="src/androidTest/kotlin" androidTest="true"/>
               <sourceProvider javaDirectories="src/sharedTest/kotlin"/></testSourceProviders>
               <testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/>
               </testFixturesSourceProviders><artifact type="UNIT_TEST"/>""",
        )

        val app = checkout.root.resolve("app")

        val tests = checkout.find("src/test")!!.facts.tests
        val main = checkout.find().facts.tests

        assertThat(tests.unit.map { it.toString() }).containsExactly("$app/src/test/java", "$app/src/test/kotlin").inOrder()
        assertThat(tests.instrumented.map { it.toString() }).containsExactly("$app/src/androidTest/kotlin")
        assertThat(tests.fixtures.map { it.toString() }).containsExactly("$app/src/testFixtures/kotlin")
        assertThat(main.unit + main.instrumented + main.fixtures).isEmpty()
    }

    @Test
    fun `main and test sources both get the module's main and generated resource directories`() {
        val checkout = Checkout(temporary)
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin" resDirectories="src/main/res:src/debug/res"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN" generatedResourceFolders="build/generated/res"/>""",
        )
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" resDirectories="src/test/res" unitTest="true"/>
               </testSourceProviders><artifact type="UNIT_TEST"/>""",
        )

        val resources = checkout.find().facts.resources.map { checkout.root.relativize(it).toString() }
        val beside = checkout.find("src/test")!!.facts.resources.map { checkout.root.relativize(it).toString() }

        assertThat(resources).containsExactly("app/src/main/res", "app/src/debug/res", "app/build/generated/res").inOrder()
        assertThat(beside).containsExactly("app/src/main/res", "app/src/debug/res", "app/build/generated/res").inOrder()
    }

    @Test
    fun `lint gets module resource classes for tests only if their model includes them`() {
        val checkout = Checkout(temporary)
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes:build/r/R.jar" type="MAIN"/>""",
        )
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/></testSourceProviders>
               <artifact type="UNIT_TEST"/>""",
            roots = ":@@:app::debug,:@@:lib::debug,:@@:plain::debug,external",
        )
        checkout.model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin"/></testFixturesSourceProviders>
               <artifact type="TEST_FIXTURES"/>""",
            roots = ":@@:app::packaged,:@@:lib::debug,:@@:plain::debug,external",
        )
        checkout.model(
            "release",
            """<testSourceProviders><sourceProvider javaDirectories="src/androidTest/kotlin" androidTest="true"/></testSourceProviders>
               <artifact classOutputs="build/device/R.jar" type="ANDROID_TEST"/>""",
            roots = ":@@:app::debug,:@@:lib::debug,:@@:plain::debug,external",
        )
        listOf("app/build/r/R.jar", "app/build/device/R.jar", "app/build/jar/debug/classes.jar").forEach { checkout.file(it, COMPILED + 1_000) }
        val withheld = { sources: String -> checkout.find(sources)!!.facts.withheld.map { checkout.root.relativize(it).toString() } }
        val fixtures = checkout.find("src/testFixtures")!!.entries.map { checkout.root.relativize(it).toString() }

        assertThat(checkout.entries()).containsAtLeast("app/build/r/R.jar", "lib/build/jar/debug/R.jar")
        assertThat(fixtures).containsAtLeast("external/packaged/R.jar", "app/build/r/R.jar")
        assertThat(withheld("src/main")).isEmpty()
        assertThat(withheld("src/test")).containsExactly("app/build/r/R.jar", "app/build/jar/debug/classes.jar")
        assertThat(withheld("src/testFixtures")).isEmpty()
        assertThat(withheld("src/androidTest")).isEmpty()
    }

    @Test
    fun `lists existing annotation archives from Android libraries on the classpath`() {
        val checkout = Checkout(temporary)
        val archive = checkout.file("external/annotated/annotations.zip", COMPILED)
        checkout.file("external/ships/annotations.zip", COMPILED)
        checkout.model(
            "debug",
            """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders><artifact classOutputs="build/classes" type="MAIN"/>""",
            roots = "external,annotated,bare",
        )

        assertThat(checkout.find().facts.annotations).containsExactly(archive)
    }

    @Test
    fun `reports core library desugaring and lists desugared method files only for main sources`() {
        val plain = Checkout(temporary.resolve("plain")).find().facts
        val checkout = Checkout(temporary.resolve("checkout"))
        val listed = checkout.file("external/desugared.txt", COMPILED)
        val gone = checkout.root.resolve("external/gone.txt")
        checkout.model(
            "debug",
            """<buildFeatures coreLibraryDesugaring="true"/>
               <sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
               <artifact classOutputs="build/classes" type="MAIN" desugaredMethodsFiles="$listed:$gone"/>""",
        )
        checkout.model(
            "debugUnitTest",
            """<buildFeatures coreLibraryDesugaring="true"/>
               <testSourceProviders><sourceProvider javaDirectories="src/test/kotlin" unitTest="true"/></testSourceProviders>
               <artifact type="UNIT_TEST" desugaredMethodsFiles="$listed"/>""",
        )

        val main = checkout.find().facts
        val test = checkout.find("src/test")!!.facts

        assertThat(listOf(plain.desugaring, main.desugaring, test.desugaring)).containsExactly(null, "full", "full").inOrder()
        assertThat(plain.backported).isEmpty()
        assertThat(main.backported).containsExactly(listed)
        assertThat(test.backported).isEmpty()
    }

    @Test
    fun `reads compiler output from the module's custom build location`() {
        val checkout = Checkout(temporary)
        Files.delete(checkout.root.resolve("lib/build/jar/debug/classes.jar"))
        val sources = """<sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>"""
        checkout.model("debug", """$sources<artifact classOutputs="build/classes" type="MAIN"/>""", "lib")
        assertThat(checkout.entries()).contains("lib/build/classes")

        checkout.model("debug", """$sources<artifact classOutputs="build/moved" type="MAIN"/>""", "lib")
        Files.setLastModifiedTime(checkout.root.resolve("lib/build/model/debug/module.xml"), FileTime.fromMillis(COMPILED + 6_000))
        checkout.file("lib/build/moved/META-INF/lib.kotlin_module", COMPILED + 7_000)
        val entries = checkout.entries()

        assertThat(entries).contains("lib/build/moved")
        assertThat(entries).doesNotContain("lib/build/classes")
    }

    @Test
    fun `detects recompilation even when the compiler marker has a different name`() {
        val checkout = Checkout(temporary)
        checkout.find()
        Files.delete(checkout.root.resolve("app/build/classes/META-INF/app.kotlin_module"))
        checkout.file("app/build/classes/META-INF/app_debug.kotlin_module", COMPILED + 5_000)
        val renamed = checkout.find()

        checkout.file("app/build/classes/META-INF/app_debug.kotlin_module", COMPILED + 9_000)

        assertThat(checkout.find().identity).isNotEqualTo(renamed.identity)
    }

    @Test
    fun `the next lookup sees a new marker even in an old class directory`() {
        val checkout = Checkout(temporary)
        val holding = checkout.root.resolve("app/build/classes/META-INF")
        Files.setLastModifiedTime(holding, FileTime.fromMillis(COMPILED))
        checkout.time = Instant.ofEpochMilli(COMPILED + 60_000)
        val before = checkout.find()
        val again = checkout.find()

        checkout.file("app/build/classes/META-INF/app_release.kotlin_module", COMPILED + 9_000)

        assertThat(again.identity).isEqualTo(before.identity)
        assertThat(checkout.find().identity).isNotEqualTo(before.identity)
    }

    @Test
    fun `adds a module to the classpath on its first compile`() {
        val checkout = Checkout(temporary)
        Files.delete(checkout.root.resolve("plain/build/libs/plain.jar"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF/plain.kotlin_module"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF"))
        Files.delete(checkout.root.resolve("plain/build/classes"))
        assertThat(checkout.entries().filter { it.startsWith("plain/") }).isEmpty()

        checkout.file("plain/build/classes/META-INF/plain.kotlin_module", COMPILED + 9_000)

        assertThat(checkout.entries()).contains("plain/build/classes")
    }

    @Test
    fun `a tool failure after a jar rebuild triggers a recheck regardless of when the classpath was read`() {
        val notes =
            REFRESHERS.mapIndexed { index, refresher ->
                val typed = TypedModule(temporary.resolve("$index"), refresher)
                typed.tools.reply = {
                    typed.built.file("lib/build/jar/debug/R.jar", COMPILED + 9_000)
                    error("a class changed while it was read")
                }
                runCatching { typed.run().note }.getOrElse { "thrown: ${it.message}" }
            }

        assertThat(notes.distinct()).containsExactly(REBUILDING.note)
    }

    @Test
    fun `rechecks in a new session after a module class is deleted regardless of the last classpath read`() {
        val checked =
            REFRESHERS.mapIndexed { index, refresher ->
                val typed = TypedModule(temporary.resolve("$index"), refresher)
                val gone = typed.built.file("app/build/classes/app/deep/Gone.class", COMPILED)
                typed.built.file("app/build/classes/app/deep/Kept.class", COMPILED)
                typed.tools.reply = {
                    Files.deleteIfExists(gone)
                    told()
                }
                listOf(typed.run(), typed.run(), typed.run()).map { if (it.outcome == Outcome.OK) "OK" else it.note } +
                    typed.tools.requests.map { it.environment }.distinct().size
            }

        assertThat(checked.distinct()).containsExactly(listOf(REBUILDING.note, "OK", "OK", 2))
    }
}

private val REFRESHERS = listOf<(MutableList<Runnable>) -> Executor>({ _ -> Executor(Runnable::run) }, { queued -> Executor(queued::add) })

private class TypedModule(
    directory: Path,
    refresher: (MutableList<Runnable>) -> Executor
) {
    val built = Checkout(directory.resolve("built"))
    val tools = ScriptedTools<DetektSettings>(kept = 0)
    private val models =
        ModuleModels(
            SPANS,
            Duration.ZERO,
            refresher(mutableListOf()),
            ::monotonic,
            InstantSource.fixed(LONG_AFTER),
            { emptyList() },
        ) { built.wiring }
    private val cli = directory.createDirectories().resolve("detekt-cli.jar").createFile()
    private val app =
        """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": []},
            "sections": {"detekt": {"version": "2.0.0", "plugins": [], "classpath": ["$cli"], "tasks": [
            {"name": "detektMain", "typed": true, "checked": true, "unknown": "the sync ran online", "sources": [{"path": "app/src/main/kotlin"}]}]}}}"""
    private val engine = SyncedEngine(directory.resolve("engine"), """{"path": ":", "dir": "", "script": "build.gradle"}""", app)
    private val steered =
        object : Build by engine.host.build {
            override fun classpath(checkout: com.toasttab.entangler.analyzer.api.Checkout, module: String, sources: String) =
                models.find(built.worktree, module, sources)

            override fun reread(checkout: com.toasttab.entangler.analyzer.api.Checkout, module: String, sources: String, task: String?) =
                models.reread(built.worktree, module, sources, task)
        }
    private val host =
        object : Host by engine.host {
            override val build = steered
        }
    private val analyzer = DetektAnalyzer(true, host, tools)

    fun run(): Verdict =
        (analyzer.plan(engine.target("app/src/main/kotlin/app/A.kt", "package app\n\nclass A\n")) as Plan.Run).body()
}
