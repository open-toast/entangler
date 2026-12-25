package com.toasttab.entangler

import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.antRegex
import com.toasttab.entangler.workspace.lintVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BUILD =
    """{
  "build": "",
  "logic": "test",
  "follows": [{"tool": "detekt", "version": "2.0.0", "catalog": "gradle/libs.versions.toml", "key": "detekt"}],
  "states": {"held": {"bytes": "AAEC", "local": [".editorconfig", "rules/build/libs/ktlint-rules.jar"], "fetched": ["/gradle/cache/ktlint-cli-1.8.0.jar"]}},
  "projects": [
    {
      "path": ":", "dir": "", "script": "build.gradle", "scriptHash": "root",
      "detekt": {"version": "2.0.0", "plugins": ["rules/build/libs/rules.jar"], "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "build-logic", "includes": ["**/*.kt", "**/*.kts"], "excludes": ["**/build/**"]}], "includes": ["**/*.kt", "**/*.kts"]}
      ]},
      "spotless": {"lib": ["/gradle/cache/spotless-lib-4.12.0.jar"], "formats": [
        {"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["build-logic/**/*.kt"]}],
         "excluded": [{"path": "", "includes": ["**/build/**"]}], "steps": [{"name": "ktlint", "state": "held"}]},
        {"name": "toml", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "", "includes": ["gradle/libs.versions.toml"]}], "steps": [],
         "unable": "no repository holds it"}
      ]},
      "tasks": {"detekt": ["detekt"], "spotlessCheck": ["spotless"], "check": ["detekt", "spotless"]},
      "umbrellas": {"build": ["detekt", "spotless"]}
    },
    {
      "path": ":app", "dir": "app", "script": "app/build.gradle", "scriptHash": "one", "synced": 2,
      "detekt": {"version": "2.0.0", "plugins": ["rules/build/libs/rules.jar", "io.nlopez.compose.rules:detekt:0.7.0"], "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "app/src/main/kotlin"}, {"path": "app/src/test/kotlin"}], "includes": ["**/*.kt"]},
        {"name": "detektTestFixturesSourceSet", "typed": false, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "app/src/testFixtures/kotlin"}]},
        {"name": "detektDebug", "typed": true, "configs": ["config/typed.yml"], "baseline": "config/typed-baseline.xml", "jvmTarget": "21", "sources": [{"path": "app/src/main/kotlin"}]},
        {"name": "detektRelease", "typed": true, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "app/src/main/kotlin"}, {"path": "app/src/release/kotlin"}]}
      ]},
      "lint": {"agp": "9.5.1", "checks": ["rules/build/libs/lint-checks.jar"], "config": "config/lint.xml", "baseline": "config/lint-baseline.xml", "models": ["app/build/model/debug"]},
      "spotless": {"lib": ["/gradle/cache/spotless-lib-4.12.0.jar"], "formats": [
        {"name": "kotlin", "ending": "UNIX", "encoding": "UTF-8", "targets": [{"path": "app", "includes": ["src/**/*.kt"]}], "steps": [{"name": "ktlint", "state": "held"}]},
        {"name": "kotlinGradle", "ending": "WINDOWS", "encoding": "UTF-8", "targets": [{"path": "app", "includes": ["*.gradle.kts"]}],
         "steps": [{"name": "ktlint", "state": "held"}, {"name": "licenseHeader", "state": "other"}]}
      ]},
      "tasks": {"detekt": ["detekt"], "detektDebug": ["detekt-tr"], "lint": ["lint"], "lintDebug": ["lint"], "spotlessCheck": ["spotless"]},
      "umbrellas": {"check": ["detekt", "spotless", "lint"]}
    },
    {"path": ":app", "dir": "app", "script": "app/build.gradle", "scriptHash": "two", "synced": 1, "lint": {"agp": "9.6.0", "models": []}}
  ]
}"""

private const val SOURCE = "app/src/main/kotlin/A.kt"

private class Synced(
    appScript: String = "one",
    private val catalog: Map<String, String> = emptyMap(),
    unsynced: List<String> = emptyList()
) {
    private val scripts = mapOf("build.gradle" to "root", "app/build.gradle" to appScript)
    val wiring = Wiring(listOf(WiringReader().build(parseObject(BUILD)!!)), unsynced, { scripts.getValue(it) }) { catalog }
}

class WiringTest {
    @Test
    fun `matches ant patterns the same way Gradle does`() {
        assertTrue(antRegex("src/**/*.kt").matches("src/main/kotlin/A.kt"))
        assertTrue(antRegex("src/**/*.kt").matches("src/A.kt"))
        assertFalse(antRegex("src/**/*.kt").matches("other/src/A.kt"))
        assertTrue(antRegex("*.gradle.kts").matches("build.gradle.kts"))
        assertFalse(antRegex("*.gradle.kts").matches("nested/build.gradle.kts"))
        assertTrue(antRegex("**/build/**").matches("a/build/generated/A.kt"))
        assertTrue(antRegex("build/").matches("build/generated/A.kt"))
        assertFalse(antRegex("**/*.kt").matches("a/A.kts"))
    }

    @Test
    fun `uses the nearest project's detekt task that includes the file`() {
        val wiring = Synced().wiring

        assertEquals(":app", wiring.detekt("app/src/main/kotlin/A.kt", false)!!.first.path)
        assertEquals(":", wiring.detekt("build-logic/rules/src/main/kotlin/Rule.kt", false)!!.first.path)
        assertNull(wiring.detekt("build-logic/rules/build/generated/Made.kt", false))
        assertNull(wiring.detekt("app/src/main/kotlin/A.java", false))
        assertNull(wiring.detekt("docs/Sample.kt", false))
    }

    @Test
    fun `uses the build's separate typed task for type resolution`() {
        val wiring = Synced().wiring

        val (_, task) = wiring.detekt("app/src/main/kotlin/A.kt", true)!!

        assertEquals("detektDebug", task.name)
        assertEquals(listOf("config/typed.yml"), task.configs)
        assertNull(wiring.detekt("app/src/release/kotlin/OnlyRelease.kt", true))
        assertNull(wiring.detekt("app/src/test/kotlin/ATest.kt", true))
    }

    @Test
    fun `ignores detekt tasks the plugin registers but the build never runs`() {
        val wiring = Synced().wiring

        assertNull(wiring.detekt("app/src/testFixtures/kotlin/Fixture.kt", false))
        assertNull(wiring.detekt("app/src/release/kotlin/OnlyRelease.kt", true))
    }

    @Test
    fun `includes all untyped detekt tasks when check runs none`() {
        val unchecked = WiringReader().build(parseObject(BUILD.replace("\"checked\": true, ", ""))!!)
        val wiring = Wiring(listOf(unchecked), emptyList(), { "one" }) { emptyMap() }

        assertEquals("detektTestFixturesSourceSet", wiring.detekt("app/src/testFixtures/kotlin/Fixture.kt", false)!!.second.name)
        assertEquals("detekt", wiring.detekt(SOURCE, false)!!.second.name)
    }

    @Test
    fun `includes any typed detekt task run by check regardless of configuration`() {
        val checked = BUILD.replace(
            "\"name\": \"detektRelease\", \"typed\": true, ",
            "\"name\": \"detektRelease\", \"typed\": true, \"checked\": true, "
        )
        val wiring = Wiring(listOf(WiringReader().build(parseObject(checked)!!)), emptyList(), { "one" }) { emptyMap() }

        assertEquals("detektRelease", wiring.detekt("app/src/release/kotlin/OnlyRelease.kt", true)!!.second.name)
        assertEquals("detektDebug", wiring.detekt(SOURCE, true)!!.second.name)
    }

    @Test
    fun `uses only matching formats in the nearest project that don't exclude the file`() {
        val wiring = Synced().wiring

        assertEquals(listOf("kotlin"), wiring.spotless(SOURCE)!!.second.map { it.name })
        assertEquals(listOf("kotlinGradle"), wiring.spotless("app/build.gradle.kts")!!.second.map { it.name })
        assertNull(wiring.spotless("app/scripts/tool.kts"))
        assertEquals(listOf("kotlin"), wiring.spotless("build-logic/rules/src/main/kotlin/Rule.kt")!!.second.map { it.name })
        assertNull(wiring.spotless("build-logic/rules/build/generated/Made.kt"))
        assertEquals("no repository holds it", wiring.spotless("gradle/libs.versions.toml")!!.second.single().unable)
    }

    @Test
    fun `looks up each format step's state by its id`() {
        val wiring = Synced().wiring
        val (spotless, formats) = wiring.spotless("app/build.gradle.kts")!!
        val state = wiring.state(formats.single().steps.first().state)!!

        assertEquals(listOf("/gradle/cache/spotless-lib-4.12.0.jar"), spotless.lib)
        assertEquals(listOf("ktlint" to "held", "licenseHeader" to "other"), formats.single().steps.map { it.name to it.state })
        assertEquals("WINDOWS" to "UTF-8", formats.single().ending to formats.single().encoding)
        assertEquals(listOf<Byte>(0, 1, 2), state.bytes.toList())
        assertEquals(listOf(".editorconfig", "rules/build/libs/ktlint-rules.jar"), state.local)
        assertEquals(listOf("/gradle/cache/ktlint-cli-1.8.0.jar"), state.fetched)
        assertNull(wiring.state("other"))
    }

    @Test
    fun `uses the project synced with the worktree's build script`() {
        val first = Synced(appScript = "one")
        val second = Synced(appScript = "two")

        assertEquals("9.5.1", first.wiring.at("app")!!.lint!!.agp)
        assertEquals("9.6.0", second.wiring.at("app")!!.lint!!.agp)
        assertEquals(emptyList(), first.wiring.outdated(SOURCE, "app") + second.wiring.outdated(SOURCE, "app"))
    }

    @Test
    fun `uses the last model and marks a never-synced build script outdated`() {
        val edited = Synced(appScript = "edited").wiring

        assertEquals("9.5.1", edited.at("app")!!.lint!!.agp)
        assertEquals(listOf("" to "app/build.gradle changed since it was synced"), edited.outdated(SOURCE, "app"))
    }

    @Test
    fun `marks files under a build script with no synced project outdated`() {
        val wiring = Synced().wiring

        assertEquals(":app", wiring.owner(SOURCE)!!.path)
        assertEquals(":", wiring.owner("added/src/main/kotlin/New.kt")!!.path)
        assertEquals(listOf("" to "added is not synced"), wiring.outdated("added/src/main/kotlin/New.kt", "added"))
    }

    @Test
    fun `marks a build outdated for its files if no model matches the worktree's build logic`() {
        val wiring = Synced(unsynced = listOf("", "tools")).wiring

        assertEquals(listOf("" to "its build logic has no synced model"), wiring.outdated(SOURCE, "app"))
        assertEquals(listOf("", "tools"), wiring.outdated("tools/src/main/kotlin/Tool.kt", null).map { it.first })
        assertEquals(emptyList(), Synced(unsynced = listOf("tools")).wiring.outdated(SOURCE, "app"))
    }

    @Test
    fun `lists tasks that only repeat analyzer work`() {
        val tasks = Synced().wiring.tasks

        assertEquals(setOf("detekt", "detektDebug", "lint", "lintDebug", "spotlessCheck"), tasks.covered.keys)
        assertEquals(setOf("detekt-tr"), tasks.covered["detektDebug"])
        assertEquals(listOf("spotlessCheck", "detekt", "detektDebug", "lint", "lintDebug"), tasks.common())
    }

    @Test
    fun `tracks rule configs, baselines, rule sources and files covered by unread formats as task inputs`() {
        val tasks = Synced().wiring.tasks

        assertEquals("config/detekt.yml", tasks.alsoReads(setOf("detekt"), listOf("docs/a.md", "config/detekt.yml")))
        assertEquals("config/typed-baseline.xml", tasks.alsoReads(setOf("detekt-tr"), listOf("config/typed-baseline.xml")))
        assertNull(tasks.alsoReads(setOf("detekt-tr"), listOf("config/baseline.xml")))
        assertEquals("rules/src/main/kotlin/Rule.kt", tasks.alsoReads(setOf("spotless"), listOf("rules/src/main/kotlin/Rule.kt")))
        assertEquals("gradle/libs.versions.toml", tasks.alsoReads(setOf("spotless"), listOf("gradle/libs.versions.toml")))
        assertEquals("app/src/main/res/layout/a.xml", tasks.alsoReads(setOf("lint"), listOf("app/src/main/res/layout/a.xml")))
        assertNull(tasks.alsoReads(setOf("detekt", "spotless"), listOf("app/src/main/res/layout/a.xml", "app/src/main/kotlin/A.kt")))
    }

    @Test
    fun `tracks the catalog key that pinned the tool version at sync`() {
        val bumped = Synced(catalog = mapOf("detekt" to "3.0.0", "compose-detekt" to "0.8.0")).wiring

        assertEquals("3.0.0", bumped.version(Tool.DETEKT, "2.0.0"))
        assertEquals("1.7.0", bumped.version(Tool.DETEKT, "1.7.0"))
        assertEquals("0.7.0", bumped.version(Tool.COMPOSE_DETEKT, "0.7.0"))
        assertEquals("2.0.0", Synced().wiring.version(Tool.DETEKT, "2.0.0"))
    }

    @Test
    fun `lists tools and rule jars built in the repository`() {
        val wiring = Synced().wiring

        assertEquals(
            setOf(Tool.DETEKT to "2.0.0", Tool.COMPOSE_DETEKT to "0.7.0", Tool.ANDROID_LINT to "32.5.1"),
            wiring.tools()
        )
        assertEquals(
            setOf("rules/build/libs/ktlint-rules.jar", "rules/build/libs/lint-checks.jar", "rules/build/libs/rules.jar"),
            wiring.artifacts()
        )
    }

    @Test
    fun `derives lint's version by adding 23 to the Android Gradle plugin's major version`() {
        assertEquals("32.5.1", lintVersion("9.5.1"))
        assertEquals("32.6.0-alpha01", lintVersion("9.6.0-alpha01"))
        assertNull(lintVersion("unknown"))
        assertEquals("0.7.0", Tool.COMPOSE_DETEKT.version("io.nlopez.compose.rules:detekt:0.7.0"))
        assertNull(Tool.COMPOSE_DETEKT.version("dev.detekt:detekt-rules-ktlint-wrapper:2.0.0"))
        assertNull(Tool.DETEKT.version("dev.detekt:detekt-cli:2.0.0"))
    }
}
