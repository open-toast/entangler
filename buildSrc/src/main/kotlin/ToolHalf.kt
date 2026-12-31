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
 * either in the jar. Tests use [heapReadingTests].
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

    heapReadingTests()
}

/**
 * Configures the test JVM to let tests wait for the JVM to enqueue all references cleared by GC before checking a heap
 * dump for references to a closed class loader.
 */
fun Project.heapReadingTests() {
    testJvm("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
}
