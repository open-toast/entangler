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

import dev.detekt.gradle.Detekt
import dev.detekt.gradle.extensions.DetektExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.withType

/**
 * Adds detekt to `check` using the version from the catalog. Analyzes each source set with its compile classpath. Uses
 * detekt's default rules as modified by `config/detekt.yml` and the rules from the `build-rules` project.
 *
 * No baseline is read. Fix each finding or mark the declaration with `@Suppress`.
 *
 * The `detekt` task runs all source set analysis tasks without analyzing any files itself.
 */
fun Project.analyzeKotlin() {
    pluginManager.apply("dev.detekt")

    configure<DetektExtension> {
        toolVersion.set(catalog.version("detekt"))
        config.setFrom(layout.settingsDirectory.file("config/detekt.yml"))
        buildUponDefaultConfig.set(true)
        parallel.set(true)
        baseline.unsetConvention()
    }

    dependencies {
        "detektPlugins"(project(":build-rules"))
    }

    val analyses = tasks.withType<Detekt>().matching { it.name != "detekt" && !it.name.endsWith("SourceSet") }

    tasks.named<Detekt>("detekt") {
        setSource(files())
        dependsOn(analyses)
    }
}
