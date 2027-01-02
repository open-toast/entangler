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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories

class DetektTest(
    @param:TempDir private val temporary: Path
) {
    private val checkout = Checkout(temporary.resolve("checkout").createDirectories())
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

    private fun compiling(name: String, vararg libraries: String, sources: String = "src/main/kotlin", configure: (KotlinCompile) -> Unit = {}) {
        project.gradle.startParameter.isOffline = true
        project.tasks.register(name, KotlinCompile::class.java) {
            it.source(sources)
            it.libraries.from(*libraries)
            it.destinationDirectory.set(project.layout.buildDirectory.dir("classes/$name"))
            configure(it)
        }
    }

    private fun resolving(name: String, vararg libraries: String, sources: String = "src/main/kotlin", configure: (Detekt) -> Unit = {}) {
        project.tasks.register(name, Detekt::class.java) {
            it.source(sources)
            it.libraries.from(*libraries)
            configure(it)
        }
    }

    private fun tasks(): Map<Any?, Map<String, Any?>> =
        checkout.reported().at("sections").at("detekt").all("tasks").associateBy { it["name"] }

    @Test
    fun `matches a typed detekt task to a compile task by classpath regardless of task names`() {
        compiling("compileKotlin", "libs/core.jar", "libs/shared.jar")
        compiling("compileHarborAuditKotlin", "libs/harbor.jar", "libs/shared.jar")
        resolving("inspect", "build/classes/compileHarborAuditKotlin", "libs/harbor.jar", "libs/shared.jar")
        resolving("detektHarborAudit", "build/classes/compileKotlin", "libs/core.jar", "libs/shared.jar")

        val tasks = tasks()

        assertThat(tasks.getValue("inspect")["compile"]).isEqualTo("compileHarborAuditKotlin")
        assertThat(tasks.getValue("inspect")["unknown"]).isNull()
        assertThat(tasks.getValue("detektHarborAudit")["compile"]).isEqualTo("compileKotlin")
    }

    @Test
    fun `identifies the compile task from plugin wiring even when libraries are unreadable before a build`() {
        compiling("compileHarborDebugKotlin") {
            it.libraries.from(project.provider<Any> { error("processHarborDebugResources has not completed") })
        }
        compiling("compileKotlin", "libs/core.jar")
        project.tasks.register("inspect", Detekt::class.java) { detekt ->
            val sibling = project.tasks.named("compileHarborDebugKotlin", KotlinCompile::class.java).map { it }
            detekt.source("src/main/kotlin")
            detekt.libraries.convention(project.files("build/classes/compileHarborDebugKotlin"), sibling.flatMap { it.libraries.elements })
        }
        project.gradle.startParameter.isOffline = false

        val inspect = tasks().getValue("inspect")

        assertThat(inspect["compile"]).isEqualTo("compileHarborDebugKotlin")
        assertThat(inspect["unknown"]).isNull()
        assertThat(inspect["via"]).isEqualTo("provider")
    }

    @Test
    fun `reports a provider with no task and records the compile task matched by classpath`() {
        compiling("compileKotlin", "libs/core.jar")
        resolving("detektMain", "build/classes/compileKotlin") { it.libraries.from(project.provider { project.files("libs/core.jar") }) }
        resolving("detektOther", "build/classes/compileKotlin") { it.libraries.from(project.provider { project.files("libs/other.jar") }) }

        val tasks = tasks()

        assertThat(tasks.getValue("detektMain")["compile"]).isEqualTo("compileKotlin")
        assertThat(tasks.getValue("detektMain")["via"]).isEqualTo("classpath")
        assertThat(tasks.getValue("detektOther")["compile"]).isNull()
        assertThat(tasks.getValue("detektOther")["via"]).isNull()
        assertThat(tasks.getValue("detektOther")["unknown"] as String)
            .matches(
                "the compile task its libraries are made from could not be read on this Gradle: .* has no provider, and " +
                    "no Kotlin compile task of the project compiles against what it resolves types against"
            )
    }

    @Test
    fun `explains why no compile task matches an unrelated or partial classpath`() {
        compiling("compileKotlin", "libs/core.jar", "libs/shared.jar")
        resolving("detektMain", "build/classes/compileKotlin", "libs/core.jar", "libs/shared.jar", "libs/more.jar")
        resolving("detektLess", "build/classes/compileKotlin", "libs/core.jar")
        resolving("detektElsewhere", "build/classes/compileKotlin", "libs/core.jar", "libs/shared.jar", sources = "src/other/kotlin")

        val tasks = tasks()

        listOf("detektMain", "detektLess", "detektElsewhere").forEach { name ->
            assertThat(tasks.getValue(name)["compile"]).isNull()
            assertThat(tasks.getValue(name)["unknown"])
                .isEqualTo("no Kotlin compile task of the project compiles against what it resolves types against")
            assertThat(tasks.getValue(name).at("compiler")["unable"]).isEqualTo(tasks.getValue(name)["unknown"])
        }
    }

    @Test
    fun `leaves the compile task unset and lists all matches when several classpaths match`() {
        compiling("compileKotlin", "libs/core.jar")
        compiling("compileHarborKotlin", "build/classes/compileKotlin", "libs/core.jar")
        resolving("detektMain", "build/classes/compileKotlin", "libs/core.jar")

        val main = tasks().getValue("detektMain")

        assertThat(main["compile"]).isNull()
        assertThat(main["unknown"]).isEqualTo("compileHarborKotlin and compileKotlin all compile against what it resolves types against")
    }

    @Test
    fun `reports no compile task because online sync skips compile classpaths`() {
        compiling("compileKotlin", "libs/core.jar")
        resolving("detektMain", "build/classes/compileKotlin", "libs/core.jar")
        project.gradle.startParameter.isOffline = false

        val main = tasks().getValue("detektMain")

        assertThat(main["compile"]).isNull()
        assertThat(main["unknown"]).isEqualTo("the sync ran online")
    }

    @Test
    fun `leaves the compile task unset and reports Gradle's error for unreadable libraries`() {
        compiling("compileKotlin", "libs/core.jar")
        resolving("detektMain", "build/classes/compileKotlin") {
            it.libraries.from(project.provider<Any> { error("Could not find app:core:1.0.") })
        }

        val main = tasks().getValue("detektMain")

        assertThat(main["compile"]).isNull()
        assertThat(main["unknown"] as String).contains("Could not find app:core:1.0.")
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
                "unknown" to null,
                "via" to null,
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
        val fetched = temporary.resolve("fetched").createDirectories().toRealPath().resolve("kotlin-parcelize-compiler-2.5.0.jar").toFile()
        compiling("compileDebugKotlin", "libs/debug.jar") {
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
        compiling("compileKotlin", "libs/main.jar")
        project.tasks.register("compileOtherKotlin") { it.description = "not a Kotlin compile task" }
        resolving("detektDebug", "build/classes/compileDebugKotlin", "libs/debug.jar")
        resolving("detektMain", "build/classes/compileKotlin", "libs/main.jar")
        resolving("detektOther", "build/classes")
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
            compiling("compile${variant}Kotlin", "libs/$variant.jar") { it.pluginClasspath.from(plugins) }
            resolving("detekt$variant", "build/classes/compile${variant}Kotlin", "libs/$variant.jar")
        }

        val tasks = checkout.reported().at("sections").at("detekt").all("tasks").associateBy { it["name"] }

        assertThat(resolved).containsExactly("Debug", "Other")
        assertThat(tasks.getValue("detektRelease").at("compiler")["unable"]).isEqualTo(tasks.getValue("detektDebug").at("compiler")["unable"])
    }

    @Test
    fun `skips plugin resolution and reports no plugins when only the default scripting plugin is present`() {
        val plugins = project.configurations.create("plugins")
        project.dependencies.add("plugins", "org.jetbrains.kotlin:kotlin-scripting-compiler-embeddable:2.5.0")
        compiling("compileKotlin", "libs/main.jar") { it.pluginClasspath.from(plugins) }
        resolving("detektMain", "build/classes/compileKotlin", "libs/main.jar")

        val compiler = checkout.reported().at("sections").at("detekt").all("tasks").single { it["name"] == "detektMain" }.at("compiler")

        assertThat(compiler["plugins"]).isEqualTo(emptyList<String>())
        assertThat(compiler["unable"]).isNull()
    }

    @Test
    fun `reports Gradle's plugin resolution error alongside the remaining compiler settings`() {
        compiling("compileKotlin", "libs/main.jar") {
            it.pluginClasspath.from(project.provider<Any> { error("Could not find app:plugin:1.0.") })
        }
        resolving("detektMain", "build/classes/compileKotlin", "libs/main.jar") { it.optIn.add("app.Experimental") }

        val compiler = checkout.reported().at("sections").at("detekt").all("tasks").single { it["name"] == "detektMain" }.at("compiler")

        assertThat(compiler["unable"] as String).endsWith("Could not find app:plugin:1.0.")
        assertThat(compiler["optIn"]).isEqualTo(listOf("app.Experimental"))
        assertThat(compiler.keys).doesNotContain("plugins")
    }

    @Test
    fun `lists detekt and plugin jars resolved by the task with checkout-relative paths for local jars`() {
        val fetched = temporary.resolve("fetched").createDirectories().toRealPath().resolve("detekt-cli-2.0.0.jar").toFile()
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
