package com.toasttab.entangler

import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.NO_SCRIPT
import com.toasttab.entangler.workspace.Repo
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val MODEL =
    """{
  "projects": [
    {"path": ":app", "dir": "app", "classes": ["app/build/classes"], "lint": {"models": ["app/build/model/debug", "app/build/model/debugUnitTest", "app/build/model/debugTestFixtures"]}},
    {"path": ":lib", "dir": "lib", "classes": ["lib/build/classes"], "offers": [["lib/build/jar/debug/classes.jar", "lib/build/jar/debug/R.jar"]]},
    {"path": ":plain", "dir": "plain", "classes": ["plain/build/classes"], "offers": [["plain/build/libs/plain.jar"]]}
  ]
}"""

private const val COMPILED = 1_700_000_000_000L

private class Checkout {
    val root: Path = Files.createTempDirectory("module-models").toRealPath()
    val worktree = Worktree(root, Repo(root))
    val wiring = Wiring(listOf(WiringReader().build(parseObject(MODEL)!!)), emptyList(), { NO_SCRIPT }) { emptyMap() }
    val external: Path = file("external/external.jar", COMPILED)
    val models = ModuleModels(0, Runnable::run) { wiring }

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
    }

    fun model(name: String, variant: String) {
        val model = root.resolve("app/build/model/$name").createDirectories()
        model.resolve("module.xml").writeText("""<lint-module type="LIBRARY" bootClassPath="" compileTarget="android-36"/>""")
        model.resolve(
            "debug-artifact-dependencies.xml"
        ).writeText("""<dependencies><compile roots=":@@:lib::debug,:@@:plain::debug,external"/></dependencies>""")
        model.resolve("debug-artifact-libraries.xml").writeText(
            """<libraries>
              <library name=":@@:lib::debug" project=":lib"/>
              <library name=":@@:plain::debug" project=":plain"/>
              <library name="external" jars="$external"/>
              <library name="unused" jars="${root.resolve("external/unused.jar")}"/>
            </libraries>"""
        )
        model.resolve("debug.xml").writeText("""<variant package="app" minSdkVersion="26" targetSdkVersion="36">$variant</variant>""")
    }

    fun file(relPath: String, modified: Long): Path =
        root.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText("")
            Files.setLastModifiedTime(it, FileTime.fromMillis(modified))
        }

    fun find(sources: String): ModuleClasspath? =
        models.find(worktree, "app", sources)

    fun find(): ModuleClasspath =
        find("src/main")!!

    fun entries(): List<String> =
        find().entries.map { root.relativize(it).toString() }
}

class ModuleModelsTest {
    @Test
    fun `uses the module's build jars on the classpath`() {
        val checkout = Checkout()

        assertEquals(
            listOf(
                "lib/build/jar/debug/classes.jar",
                "lib/build/jar/debug/R.jar",
                "plain/build/libs/plain.jar",
                "external/external.jar",
                "app/build/classes"
            ),
            checkout.entries(),
        )
        assertEquals(listOf("app/build/classes"), checkout.find().friends.map { checkout.root.relativize(it).toString() })
    }

    @Test
    fun `uses class directories when the module was compiled after its jar`() {
        val checkout = Checkout()
        checkout.file("lib/build/classes/META-INF/lib.kotlin_module", COMPILED + 5_000)

        val entries = checkout.entries()

        assertContains(entries, "lib/build/classes")
        assertFalse("lib/build/jar/debug/classes.jar" in entries)
        assertContains(entries, "plain/build/libs/plain.jar")
    }

    @Test
    fun `uses class directories for a module without jars`() {
        val checkout = Checkout()
        Files.delete(checkout.root.resolve("lib/build/jar/debug/classes.jar"))

        assertEquals("lib/build/classes", checkout.entries().first())
    }

    @Test
    fun `the classpath stays the same when nothing is rebuilt`() {
        val checkout = Checkout()

        assertSame(checkout.find(), checkout.find())
    }

    @Test
    fun `rebuilding a jar changes the compiler session key`() {
        val checkout = Checkout()
        val before = checkout.find()
        checkout.file("lib/build/jar/debug/R.jar", COMPILED + 9_000)

        val after = checkout.find()

        assertEquals(before.entries, after.entries)
        assertNotEquals(before.identity, after.identity)
    }

    @Test
    fun `recompiling the module changes the compiler session key`() {
        val checkout = Checkout()
        val before = checkout.find()
        checkout.file("app/build/classes/META-INF/app.kotlin_module", COMPILED + 9_000)

        assertNotEquals(before.identity, checkout.find().identity)
    }

    @Test
    fun `a model covers only its listed source directories`() {
        val checkout = Checkout()

        assertNotNull(checkout.find("src/debug"))
        assertNull(checkout.find("src/test"))
        assertNull(checkout.find("src/testFixtures"))
        assertNull(checkout.find("elsewhere"))
    }

    @Test
    fun `test sources use their declared model and see the module's main classes`() {
        val checkout = Checkout()
        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/test/kotlin:src/sharedTest/kotlin"/></testSourceProviders><artifact type="UNIT_TEST"/>"""
        )

        val test = checkout.find("src/test")!!

        assertTrue(test.test)
        assertFalse(checkout.find().test)
        assertEquals(checkout.root.resolve("app/build/model/debugUnitTest"), test.origin)
        assertEquals(listOf(checkout.root.resolve("app/build/classes")), test.friends)
        assertNotNull(checkout.find("src/sharedTest"))
    }

    @Test
    fun `test fixtures aren't test sources and see their own compiled classes`() {
        val checkout = Checkout()
        checkout.model(
            "debugTestFixtures",
            """<testFixturesSourceProviders><sourceProvider javaDirectories="src/testFixtures/kotlin" testFixture="true"/></testFixturesSourceProviders>
               <artifact classOutputs="build/fixtures:build/missing" type="TEST_FIXTURES"/>""",
        )
        checkout.file("app/build/fixtures/META-INF/app_fixtures.kotlin_module", COMPILED)

        val fixtures = checkout.find("src/testFixtures")!!

        assertFalse(fixtures.test)
        assertEquals(listOf("app/build/classes", "app/build/fixtures"), fixtures.friends.map { checkout.root.relativize(it).toString() })
        assertEquals(fixtures.friends, fixtures.entries.takeLast(2))

        checkout.file("app/build/fixtures/META-INF/app_fixtures.kotlin_module", COMPILED + 9_000)
        assertNotEquals(fixtures.identity, checkout.find("src/testFixtures")!!.identity)
    }

    @Test
    fun `finds a model built after the first lookup`() {
        val checkout = Checkout()
        assertNull(checkout.find("src/androidTest"))

        checkout.model(
            "debugUnitTest",
            """<testSourceProviders><sourceProvider javaDirectories="src/androidTest/kotlin"/></testSourceProviders><artifact type="ANDROID_TEST"/>"""
        )

        assertNotNull(checkout.find("src/androidTest"))
    }

    @Test
    fun `adds a module to the classpath on its first compile`() {
        val checkout = Checkout()
        Files.delete(checkout.root.resolve("plain/build/libs/plain.jar"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF/plain.kotlin_module"))
        Files.delete(checkout.root.resolve("plain/build/classes/META-INF"))
        Files.delete(checkout.root.resolve("plain/build/classes"))
        assertFalse(checkout.entries().any { it.startsWith("plain/") })

        checkout.file("plain/build/classes/META-INF/plain.kotlin_module", COMPILED + 9_000)

        assertContains(checkout.entries(), "plain/build/classes")
    }
}
