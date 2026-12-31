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

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("com.android.lint")
    id("dev.detekt")
    id("com.diffplug.spotless")
    id("todo.tested")
}

kotlin {
    jvmToolchain(21)
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(isolated.rootProject.projectDirectory.file("config/detekt.yml"))
}

spotless {
    ratchetFrom = "main"
    kotlin {
        ktlint("1.8.0")
        target("src/**/*.kt")
        suppressLintsFor {
            step = "ktlint"
            shortCode = "standard:max-line-length"
        }
    }
}

tasks.named("check") {
    dependsOn("detektMain", "detektTest")
}

dependencies {
    implementation(project(":clock"))

    testImplementation(testFixtures(project(":clock")))
    testImplementation(kotlin("test"))
}
