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
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.parcelize")
    id("dev.detekt")
    id("com.diffplug.spotless")
}

android {
    namespace = "com.example.todo"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.example.todo"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        baseline = file("lint-baseline.xml")
        checkTestSources = true
        warningsAsErrors = false
        abortOnError = true
        error += setOf("HardcodedText", "ContentDescription", "InflateParams", "VisibleForTests")
    }

    testFixtures {
        enable = true
    }
}

kotlin {
    compilerOptions {
        optIn.add("kotlin.contracts.ExperimentalContracts")
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(
        isolated.rootProject.projectDirectory.file("config/detekt.yml"),
        isolated.rootProject.projectDirectory.file("config/detekt-app.yml"),
    )
    baseline = file("detekt-baseline.xml")
}

spotless {
    kotlin {
        ktlint("1.8.0")
        target("src/**/*.kt")
    }
}

dependencies {
    implementation(project(":core"))
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.exifinterface)

    debugImplementation(project(":debugtools"))

    detektPlugins(project(":rules"))
}

tasks.named("check") {
    dependsOn("detektMain")
}

tasks.register("sampleCheck")
