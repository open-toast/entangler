package com.toasttab.entangler

import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.WiringReader
import com.toasttab.entangler.workspace.antRegex
import com.toasttab.entangler.workspace.lintVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val BUILD =
    """{
  "build": "",
  "logic": "test",
  "follows": [{"tool": "ktlint", "version": "1.8.0", "catalog": "gradle/libs.versions.toml", "key": "ktlint"}],
  "projects": [
    {
      "path": ":", "dir": "", "script": "build.gradle", "scriptHash": "root",
      "detekt": {"version": "2.0.0", "plugins": ["rules/build/libs/rules.jar"], "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": ["config/detekt.yml"], "baseline": "config/baseline.xml", "buildUponDefaultConfig": true,
         "sources": [{"path": "build-logic", "includes": ["**/*.kt", "**/*.kts"], "excludes": ["**/build/**"]}], "includes": ["**/*.kt", "**/*.kts"]}
      ]},
      "ktlint": {"version": "1.8.0", "rules": ["rules/build/libs/ktlint-rules.jar"], "targets": [{"path": "", "includes": ["build-logic/**/*.kt"]}],
                 "excluded": [{"path": "", "includes": ["**/build/**"]}], "others": [{"path": "", "includes": ["gradle/libs.versions.toml"]}]},
      "tasks": {"detekt": ["detekt"], "spotlessCheck": ["ktlint"], "check": ["detekt", "ktlint"]},
      "umbrellas": {"build": ["detekt", "ktlint"]}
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
      "ktlint": {"version": "1.8.0", "rules": ["/gradle/cache/published-rules-1.jar"], "overrides": {"max_line_length": "120", "ktlint_code_style": null},
                 "targets": [{"path": "app", "includes": ["src/**/*.kt"]}, {"path": "app", "includes": ["*.gradle.kts"]}]},
      "tasks": {"detekt": ["detekt"], "detektDebug": ["detekt-tr"], "lint": ["lint"], "lintDebug": ["lint"], "spotlessCheck": ["ktlint"]},
      "umbrellas": {"check": ["detekt", "ktlint", "lint"]}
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
    fun `ktlint covers formatter targets except excluded files`() {
        val wiring = Synced().wiring

        assertNotNull(wiring.ktlint("app/src/main/kotlin/A.kt"))
        assertNotNull(wiring.ktlint("app/build.gradle.kts"))
        assertNull(wiring.ktlint("app/scripts/tool.kts"))
        assertEquals(listOf("rules/build/libs/ktlint-rules.jar"), wiring.ktlint("build-logic/rules/src/main/kotlin/Rule.kt")!!.rules)
        assertNull(wiring.ktlint("build-logic/rules/build/generated/Made.kt"))
    }

    @Test
    fun `stores ktlint property overrides and their key`() {
        val wiring = Synced().wiring
        val app = wiring.ktlint(SOURCE)!!
        val root = wiring.ktlint("build-logic/rules/src/main/kotlin/Rule.kt")!!

        assertEquals(mapOf("max_line_length" to "120", "ktlint_code_style" to null), app.overrides)
        assertEquals(16, app.overridesKey.length)
        assertEquals(emptyMap(), root.overrides)
        assertEquals("", root.overridesKey)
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
    fun `includes rule config, baselines, rule sources and files covered by other formats`() {
        val tasks = Synced().wiring.tasks

        assertEquals("config/detekt.yml", tasks.alsoReads(setOf("detekt"), listOf("docs/a.md", "config/detekt.yml")))
        assertEquals("config/typed-baseline.xml", tasks.alsoReads(setOf("detekt-tr"), listOf("config/typed-baseline.xml")))
        assertNull(tasks.alsoReads(setOf("detekt-tr"), listOf("config/baseline.xml")))
        assertEquals("rules/src/main/kotlin/Rule.kt", tasks.alsoReads(setOf("ktlint"), listOf("rules/src/main/kotlin/Rule.kt")))
        assertEquals("gradle/libs.versions.toml", tasks.alsoReads(setOf("ktlint"), listOf("gradle/libs.versions.toml")))
        assertEquals("app/src/main/res/layout/a.xml", tasks.alsoReads(setOf("lint"), listOf("app/src/main/res/layout/a.xml")))
        assertNull(tasks.alsoReads(setOf("detekt", "ktlint"), listOf("app/src/main/res/layout/a.xml", "app/src/main/kotlin/A.kt")))
    }

    @Test
    fun `tracks the catalog key that pinned the tool version at sync`() {
        val bumped = Synced(catalog = mapOf("ktlint" to "1.9.0", "detekt" to "3.0.0")).wiring

        assertEquals("1.9.0", bumped.version(Tool.KTLINT, "1.8.0"))
        assertEquals("1.7.0", bumped.version(Tool.KTLINT, "1.7.0"))
        assertEquals("2.0.0", bumped.version(Tool.DETEKT, "2.0.0"))
        assertEquals("1.8.0", Synced().wiring.version(Tool.KTLINT, "1.8.0"))
    }

    @Test
    fun `lists tools and rule jars built in the repository`() {
        val wiring = Synced().wiring

        assertEquals(
            setOf(Tool.DETEKT to "2.0.0", Tool.COMPOSE_DETEKT to "0.7.0", Tool.KTLINT to "1.8.0", Tool.ANDROID_LINT to "32.5.1"),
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
