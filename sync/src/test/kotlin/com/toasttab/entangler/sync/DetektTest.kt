package com.toasttab.entangler.sync

import com.google.common.truth.Truth.assertThat
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektExtension
import org.junit.jupiter.api.Test

class DetektTest {
    private val checkout = Checkout()
    private val project = checkout.project

    init {
        project.extensions.create("detekt", DetektExtension::class.java).toolVersion.set("2.0.0")
        project.configurations.create("detektPlugins")
        project.tasks.register("detekt", Detekt::class.java) {
            it.source("src/main/kotlin")
            it.include("**/*.kt")
            it.exclude("**/generated/**")
            it.config.from("config/detekt.yml")
        }
    }

    @Test
    fun `reports detekt sources, settings, version and plugins`() {
        project.dependencies.add("detektPlugins", "io.nlopez.compose.rules:detekt:0.7.0")
        project.dependencies.add("detektPlugins", project.files("build/libs/rules.jar"))
        project.dependencies.add("detektPlugins", project.dependencies.project(mapOf("path" to ":")))

        val detekt = checkout.reported().at("detekt")

        assertThat(detekt["version"]).isEqualTo("2.0.0")
        assertThat(detekt["plugins"]).isEqualTo(listOf("io.nlopez.compose.rules:detekt:0.7.0", "build/libs/rules.jar", "project::"))
        assertThat(detekt.all("tasks")).containsExactly(
            mapOf(
                "name" to "detekt",
                "typed" to false,
                "configs" to listOf("config/detekt.yml"),
                "baseline" to null,
                "buildUponDefaultConfig" to false,
                "jvmTarget" to null,
                "sources" to listOf(mapOf("path" to "src/main/kotlin")),
                "includes" to listOf("**/*.kt"),
                "excludes" to listOf("**/generated/**"),
                "checked" to false
            )
        )
        assertThat(checkout.reported().at("tasks")).containsExactly("detekt", listOf("detekt"))
    }

    @Test
    fun `reports type resolution, baseline and settings for a task with a classpath`() {
        project.tasks.register("detektMain", Detekt::class.java) {
            it.source("src/main/kotlin")
            it.libraries.from("build/classes")
            it.baseline.set(project.file("config/baseline.xml"))
            it.buildUponDefaultConfig.set(true)
            it.jvmTarget.set("21")
        }
        project.tasks.register("check") { it.dependsOn("detektMain") }

        val reported = checkout.reported()
        val typed = reported.at("detekt").all("tasks").single { it["name"] == "detektMain" }

        assertThat(typed["typed"]).isEqualTo(true)
        assertThat(typed["baseline"]).isEqualTo("config/baseline.xml")
        assertThat(typed["buildUponDefaultConfig"]).isEqualTo(true)
        assertThat(typed["jvmTarget"]).isEqualTo("21")
        assertThat(typed["checked"]).isEqualTo(true)
        assertThat(
            reported.at("tasks")
        ).containsExactly("detekt", listOf("detekt"), "detektMain", listOf("detekt-tr"), "check", listOf("detekt-tr"))
    }

    @Test
    fun `omits detekt tasks without sources and omits detekt when no tasks remain`() {
        val other = checkout.child("other")
        other.tasks.register("detekt", Detekt::class.java)

        val reported = checkout.reported(other)

        assertThat(reported["detekt"]).isNull()
        assertThat(reported.at("tasks")).isEmpty()
    }
}
