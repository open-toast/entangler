package com.toasttab.entangler

import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.ModuleModels
import com.toasttab.entangler.workspace.Profile
import com.toasttab.entangler.workspace.Repo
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
import kotlin.test.assertSame

private const val PROFILE =
    """{
  "name": "test",
  "models": {
    "main": ["build/model"],
    "test": ["build/test-model"],
    "fallbackClasses": ["build/classes"],
    "dependencyJars": [["build/jar/classes.jar", "build/jar/R.jar"], ["build/libs/{name}.jar"]]
  }
}"""

private const val COMPILED = 1_700_000_000_000L

private class Checkout {
    val root: Path = Files.createTempDirectory("module-models").toRealPath()
    val worktree = Worktree(root, Repo(root, Profile(parseObject(PROFILE)!!), root))
    val external: Path = file("external/external.jar", COMPILED)
    val models = ModuleModels(0, Runnable::run)

    init {
        val model = root.resolve("app/build/model").createDirectories()
        model.resolve("module.xml").writeText("""<lint-module type="LIBRARY" bootClassPath="" compileTarget="android-36"/>""")
        model.resolve("debug-artifact-dependencies.xml").writeText("""<dependencies><compile roots=":@@:lib::debug,:@@:plain::debug,external"/></dependencies>""")
        model.resolve("debug-artifact-libraries.xml").writeText(
            """<libraries>
              <library name=":@@:lib::debug" project=":lib"/>
              <library name=":@@:plain::debug" project=":plain"/>
              <library name="external" jars="$external"/>
              <library name="unused" jars="${root.resolve("external/unused.jar")}"/>
            </libraries>"""
        )
        model.resolve("debug.xml").writeText("""<variant package="app" minSdkVersion="26" targetSdkVersion="36"><artifact classOutputs="build/classes"/></variant>""")
        file("app/build/classes/META-INF/app.kotlin_module", COMPILED)
        file("lib/build/classes/META-INF/lib.kotlin_module", COMPILED)
        file("lib/build/jar/classes.jar", COMPILED + 1_000)
        file("lib/build/jar/R.jar", COMPILED + 1_000)
        file("plain/build/classes/META-INF/plain.kotlin_module", COMPILED)
        file("plain/build/libs/plain.jar", COMPILED + 1_000)
    }

    fun file(relPath: String, modified: Long): Path =
        root.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText("")
            Files.setLastModifiedTime(it, FileTime.fromMillis(modified))
        }

    fun find(): ModuleClasspath =
        models.find(worktree, "app", false)!!

    fun entries(): List<String> =
        find().entries.map { root.relativize(it).toString() }
}

class ModuleModelsTest {
    @Test
    fun `uses the module's build jars on the classpath`() {
        val checkout = Checkout()

        assertEquals(
            listOf("lib/build/jar/classes.jar", "lib/build/jar/R.jar", "plain/build/libs/plain.jar", "external/external.jar", "app/build/classes"),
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
        assertFalse("lib/build/jar/classes.jar" in entries)
        assertContains(entries, "plain/build/libs/plain.jar")
    }

    @Test
    fun `uses class directories for a module without jars`() {
        val checkout = Checkout()
        Files.delete(checkout.root.resolve("lib/build/jar/classes.jar"))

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
        checkout.file("lib/build/jar/R.jar", COMPILED + 9_000)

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
