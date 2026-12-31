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
    id("com.android.library")
    id("com.google.devtools.ksp")
    id("dev.detekt")
}

android {
    namespace = "com.example.todo.notes"
    compileSdk = 37

    defaultConfig {
        minSdk = 23
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    sourceSets {
        getByName("main") {
            kotlin.directories.add("src/main/code")
        }
    }

    lint {
        checkTestSources = true
        abortOnError = false
    }

    testFixtures {
        enable = true
    }

    testOptions {
        customSuites {
            create("journeyTest") {
                targetVariants += "debug"
                useJunitEngine {
                    includeEngines += "junit-jupiter"
                }
                hostJar {
                    dependencies {
                        implementation(libs.dagger)
                        implementation(project.dependencies.testFixtures(project(":notes")))
                        implementation(project.dependencies.testFixtures(project(":clock")))
                        implementation(libs.junit.jupiter)
                    }
                }
            }
        }
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(isolated.rootProject.projectDirectory.file("config/detekt.yml"))
}

tasks.register<dev.detekt.gradle.Detekt>("detektDebugJourneyTest") {
    description = "Run detekt analysis for debugJourneyTest classes with type resolution"
    setSource(files("src/journeyTest/kotlin", "src/journeyTest/shared"))
    libraries.from(tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>("compileDebugJourneyTestKotlin").map { it.libraries })
}

configurations.matching { it.name == "kspDebugJourneyTestKotlinProcessorClasspath" }.configureEach {
    dependencies.add(project.dependencies.create(libs.dagger.compiler.get()))
}

val journeyParts = files(layout.buildDirectory.dir("generated/ksp/debugJourneyTest/java")).builtBy("kspDebugJourneyTestKotlin")

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().matching { it.name == "compileDebugJourneyTestKotlin" }.configureEach {
    source(journeyParts)
    source("src/journeyTest/shared")
}

tasks.withType<com.google.devtools.ksp.gradle.KspAATask>().matching { it.name == "kspDebugJourneyTestKotlin" }.configureEach {
    kspConfig.sourceRoots.from("src/journeyTest/kotlin", "src/journeyTest/shared")
}

tasks.withType<JavaCompile>().matching { it.name == "compileDebugJourneyTestJavaWithJavac" }.configureEach {
    source(journeyParts)
    val compiled = tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>("compileDebugJourneyTestKotlin").flatMap { it.destinationDirectory }
    inputs.files(compiled)
    doFirst {
        classpath += files(compiled)
    }
}

dependencies {
    implementation(libs.androidx.archCore.common)

    lintChecks(project(":checks"))

    testFixturesImplementation(project(":clock"))

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platformLauncher)
}
