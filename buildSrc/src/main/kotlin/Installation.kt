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

import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.attributes.Usage
import org.gradle.kotlin.dsl.named

/** The Gradle usage that makes the worker's installation archive available to projects that run the worker. */
const val INSTALLATION = "entangler-installation"

/** Creates a configuration named [name] that resolves to the worker's distribution archive. */
fun Project.installationArchive(name: String): Configuration {
    val configuration =
        configurations.create(name) {
            isCanBeConsumed = false
            attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(INSTALLATION)) }
        }
    dependencies.add(name, dependencies.project(mapOf("path" to ":worker")))
    return configuration
}

/**
 * Creates a configuration named [name] that resolves to the llmposter executable archive for this platform at the version
 * in the catalog. It resolves to nothing on unsupported platforms.
 *
 * In the regression suite, llmposter answers the harness in place of a model. It has its own license and is never bundled
 * with entangler.
 */
fun Project.llmposterArchive(name: String): Configuration {
    val platform = if (System.getProperty("os.name").startsWith("Mac")) "darwin" else "linux"
    val chip = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "amd64"
    val configuration = configurations.create(name) { isCanBeConsumed = false }
    if ("$platform-$chip" != "darwin-amd64") {
        dependencies.add(name, "SkillDoAI:llmposter:${catalog.version("llmposter")}:$platform-$chip@tar.gz")
    }
    return configuration
}
