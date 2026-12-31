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

package com.toasttab.entangler.analyzer.detekt.sync

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.sync.Checkout
import com.toasttab.entangler.sync.all
import com.toasttab.entangler.sync.at
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektExtension
import org.jetbrains.kotlin.gradle.tasks.CompilerPluginConfig
import org.jetbrains.kotlin.gradle.tasks.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.gradle.tasks.SubpluginOption
import org.junit.jupiter.api.Test
import java.nio.file.Files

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

        val detekt = checkout.reported().at("sections").at("detekt")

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
                "compiler" to null,
                "compile" to null,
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
        val typed = reported.at("sections").at("detekt").all("tasks").single { it["name"] == "detektMain" }

        assertThat(typed["typed"]).isEqualTo(true)
        assertThat(typed["baseline"]).isEqualTo("config/baseline.xml")
        assertThat(typed["buildUponDefaultConfig"]).isEqualTo(true)
        assertThat(typed["jvmTarget"]).isEqualTo("21")
        assertThat(typed["checked"]).isEqualTo(true)
        assertThat(reported.at("tasks"))
            .containsExactly("detekt", listOf("detekt"), "detektMain", listOf("detekt-tr"), "check", listOf("detekt-tr"))
    }

    @Test
    fun `reports compiler settings and plugins for tasks that resolve types`() {
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("kotlin-parcelize-compiler-2.5.0.jar").toFile()
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java) {
            it.compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
            it.pluginClasspath.from(fetched, project.file("plugin/build/libs/plugin.jar"))
            it.pluginOptions.add(
                CompilerPluginConfig(
                    mapOf(
                        "app.plugin" to listOf(SubpluginOption("report", project.file("build/report").path), SubpluginOption("strict", "true"))
                    )
                )
            )
        }
        project.tasks.register("compileKotlin", KotlinCompile::class.java)
        project.tasks.register("compileOtherKotlin") { it.description = "not a Kotlin compile task" }
        listOf("detektDebug", "detektMain", "detektOther").forEach { name ->
            project.tasks.register(name, Detekt::class.java) {
                it.source("src/main/kotlin")
                it.libraries.from("build/classes")
            }
        }
        project.tasks.named("detektDebug", Detekt::class.java) {
            it.languageVersion.set("2.3")
            it.apiVersion.set("2.2")
            it.freeCompilerArgs.add("-Xcontext-parameters")
            it.optIn.add("kotlin.contracts.ExperimentalContracts")
            it.explicitApi.set("strict")
        }

        val tasks = checkout.reported().at("sections").at("detekt").all("tasks").associateBy { it["name"] }

        assertThat(tasks.getValue("detektDebug")["jvmTarget"]).isNull()
        assertThat(tasks.getValue("detektDebug")["compiler"]).isEqualTo(
            mapOf(
                "languageVersion" to "2.3",
                "apiVersion" to "2.2",
                "arguments" to listOf("-Xcontext-parameters"),
                "optIn" to listOf("kotlin.contracts.ExperimentalContracts"),
                "explicitApi" to "strict",
                "plugins" to listOf(fetched.path, "plugin/build/libs/plugin.jar"),
                "pluginOptions" to listOf("plugin:app.plugin:report=<checkout>/build/report", "plugin:app.plugin:strict=true")
            )
        )
        assertThat(tasks.getValue("detektMain")["jvmTarget"]).isNull()
        assertThat(tasks.getValue("detektMain").at("compiler")["plugins"]).isEqualTo(emptyList<String>())
        assertThat(tasks.getValue("detektOther").at("compiler").keys).doesNotContain("plugins")
        assertThat(tasks.getValue("detekt")["compiler"]).isNull()
        assertThat(listOf("detektDebug", "detektMain", "detektOther", "detekt").map { tasks.getValue(it)["compile"] })
            .containsExactly("compileDebugKotlin", "compileKotlin", null, null)
            .inOrder()
    }

    @Test
    fun `resolves plugin configurations with identical declarations once across compile tasks`() {
        val resolved = mutableListOf<String>()
        listOf("Debug", "Release", "Other").forEach { variant ->
            val plugins = project.configurations.create("plugins$variant")
            project.dependencies.add(plugins.name, if (variant == "Other") "app:other:1.0" else "app:plugin:1.0")
            plugins.incoming.beforeResolve { resolved += variant }
            project.tasks.register("compile${variant}Kotlin", KotlinCompile::class.java) { it.pluginClasspath.from(plugins) }
            project.tasks.register("detekt$variant", Detekt::class.java) {
                it.source("src/main/kotlin")
                it.libraries.from("build/classes")
            }
        }

        val tasks = checkout.reported().at("sections").at("detekt").all("tasks").associateBy { it["name"] }

        assertThat(resolved).containsExactly("Debug", "Other")
        assertThat(tasks.getValue("detektRelease").at("compiler")["unable"]).isEqualTo(tasks.getValue("detektDebug").at("compiler")["unable"])
    }

    @Test
    fun `skips plugin resolution and reports no plugins when only the default scripting plugin is present`() {
        val plugins = project.configurations.create("plugins")
        project.dependencies.add("plugins", "org.jetbrains.kotlin:kotlin-scripting-compiler-embeddable:2.5.0")
        project.tasks.register("compileKotlin", KotlinCompile::class.java) { it.pluginClasspath.from(plugins) }
        project.tasks.register("detektMain", Detekt::class.java) {
            it.source("src/main/kotlin")
            it.libraries.from("build/classes")
        }

        val compiler = checkout.reported().at("sections").at("detekt").all("tasks").single { it["name"] == "detektMain" }.at("compiler")

        assertThat(compiler["plugins"]).isEqualTo(emptyList<String>())
        assertThat(compiler["unable"]).isNull()
    }

    @Test
    fun `reports Gradle's plugin resolution error alongside the remaining compiler settings`() {
        project.tasks.register("compileKotlin", KotlinCompile::class.java) {
            it.pluginClasspath.from(project.provider<Any> { error("Could not find app:plugin:1.0.") })
        }
        project.tasks.register("detektMain", Detekt::class.java) {
            it.source("src/main/kotlin")
            it.libraries.from("build/classes")
            it.optIn.add("app.Experimental")
        }

        val compiler = checkout.reported().at("sections").at("detekt").all("tasks").single { it["name"] == "detektMain" }.at("compiler")

        assertThat(compiler["unable"] as String).endsWith("Could not find app:plugin:1.0.")
        assertThat(compiler["optIn"]).isEqualTo(listOf("app.Experimental"))
        assertThat(compiler.keys).doesNotContain("plugins")
    }

    @Test
    fun `lists detekt and plugin jars resolved by the task with checkout-relative paths for local jars`() {
        val fetched = Files.createTempDirectory("fetched").toRealPath().resolve("detekt-cli-2.0.0.jar").toFile()
        project.tasks.named("detekt", Detekt::class.java) {
            it.detektClasspath.from(fetched)
            it.pluginClasspath.from(fetched.resolveSibling("rules-0.7.0.jar"), project.file("build/libs/rules.jar"))
        }

        val detekt = checkout.reported().at("sections").at("detekt")

        assertThat(detekt["classpath"]).isEqualTo(listOf(fetched.path))
        assertThat(detekt["pluginClasspath"]).isEqualTo(listOf(fetched.resolveSibling("rules-0.7.0.jar").path, "build/libs/rules.jar"))
        assertThat(detekt["unable"]).isNull()
    }

    @Test
    fun `reports Gradle's jar resolution error alongside the rest of the detekt settings`() {
        project.tasks.named("detekt", Detekt::class.java) {
            it.detektClasspath.from(project.provider<Any> { error("Could not find dev.detekt:detekt-cli:2.0.0.\nSearched nowhere") })
        }

        val detekt = checkout.reported().at("sections").at("detekt")

        assertThat(detekt["unable"] as String).endsWith("Could not find dev.detekt:detekt-cli:2.0.0.")
        assertThat(detekt["classpath"]).isNull()
        assertThat(detekt.all("tasks").map { it["name"] }).containsExactly("detekt")
    }

    @Test
    fun `omits detekt tasks without sources and omits detekt when no tasks remain`() {
        val other = checkout.child("other")
        other.tasks.register("detekt", Detekt::class.java)

        val reported = checkout.reported(other)

        assertThat(reported.at("sections")["detekt"]).isNull()
        assertThat(reported.at("tasks")).isEmpty()
    }
}
