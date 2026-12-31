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
import org.gradle.api.plugins.BasePluginExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.project

/**
 * Configures this project as the tool half of its parent analyzer module. The jar name includes both project names. The tool
 * compiles against the parent module and shares its settings package and contract with the worker at runtime without bundling
 * either in the jar. Tests use [unloadingTests].
 */
fun Project.toolHalf() {
    val analyzer = path.substringBeforeLast(':')

    configure<BasePluginExtension> {
        archivesName.set(path.trim(':').replace(':', '-'))
    }

    dependencies {
        "compileOnly"(project(analyzer))

        "testImplementation"(project(analyzer))
        "testImplementation"(testFixtures(project(":analyzer-api")))
    }

    unloadingTests()
}

/**
 * Runs the project's tests in a JVM that never retains soft references based on age. This lets tests detect other
 * references to a closed class loader.
 */
fun Project.unloadingTests() {
    testJvm("-XX:SoftRefLRUPolicyMSPerMB=0")
}
