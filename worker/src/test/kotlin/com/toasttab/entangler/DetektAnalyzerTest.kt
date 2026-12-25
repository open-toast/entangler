package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.DetektAnalyzer
import com.toasttab.entangler.engine.Loaders
import com.toasttab.entangler.engine.Plan
import org.junit.jupiter.api.Test
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val ROOT_PROJECT = """{"path": ":", "dir": "", "script": "build.gradle"}"""
private const val SOURCE = "app/src/main/kotlin/A.kt"

private fun app(configs: String): String =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "detekt": {"version": "2.0.0", "plugins": [], "tasks": [
        {"name": "detekt", "typed": false, "checked": true, "configs": [$configs], "sources": [{"path": "app/src/main/kotlin"}]}
    ]}}"""

class DetektAnalyzerTest {
    private fun plan(configs: String, present: List<String>): Plan {
        val engine = SyncedEngine(ROOT_PROJECT, app(configs))
        engine.host.home.tools.resolve("detekt-2.0.0").createDirectories()
        present.forEach { engine.synced.main.resolve(it).also { file -> file.parent.createDirectories() }.writeText("") }
        return DetektAnalyzer("detekt", false, engine.host, Loaders(1)).plan(engine.target(SOURCE, "class A\n"))
    }

    @Test
    fun `uses detekt defaults when the task names no config`() {
        assertThat(plan("", emptyList())).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `uses only the task's configs present in the checkout`() {
        assertThat(plan(""""config/detekt.yml", "config/more.yml"""", listOf("config/detekt.yml"))).isInstanceOf(Plan.Run::class.java)
    }

    @Test
    fun `skips the task when none of its configs exist in the checkout`() {
        val skipped = plan(""""config/detekt.yml"""", emptyList()) as Plan.Skip

        assertThat(skipped.reason).contains("has none of the configs of detekt")
    }
}
