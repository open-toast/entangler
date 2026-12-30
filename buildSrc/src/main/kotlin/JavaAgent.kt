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
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.named

/**
 * Configures the project as a Java agent for Gradle daemons. Targets the catalog's `gradle-jvm`, the oldest JVM supported by
 * the daemon, and adds ASM. The JVM loads the agent from a single jar, so the jar includes all runtime dependencies. The
 * module supplies the `Premain-Class`. Tests receive the path to the Gradle distribution running this build in
 * `entangler.gradleHome`.
 */
fun Project.javaAgent() {
    bytecode(catalog.version("gradle-jvm"))

    dependencies {
        "implementation"(catalog.library("asm"))
    }

    val runtime = configurations.named("runtimeClasspath")
    tasks.named<Jar>("jar") {
        from(runtime.map { jars -> jars.map { zipTree(it) } }) {
            exclude("META-INF/**", "module-info.class")
        }
    }

    testJvm("-Dentangler.gradleHome=${gradle.gradleHomeDir}")
}
