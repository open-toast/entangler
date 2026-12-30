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
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
        exclusiveContent {
            forRepository {
                maven("https://repo.gradle.org/gradle/libs-releases") {
                    name = "gradleLibraries"
                }
            }
            filter { includeModule("org.gradle", "gradle-tooling-api") }
        }
        exclusiveContent {
            forRepository {
                ivy("https://github.com/SkillDoAI/llmposter/releases/download") {
                    name = "llmposter"
                    patternLayout { artifact("v[revision]/[module]-v[revision]-[classifier].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("SkillDoAI", "llmposter") }
        }
    }
}

rootProject.name = "entangler"

include("analyzer-api")
include("analyzer-buf")
include("analyzer-buf:sync")
include("analyzer-detekt")
include("analyzer-detekt:sync")
include("analyzer-detekt:tool")
include("analyzer-lint")
include("analyzer-lint:sync")
include("analyzer-lint:tool")
include("analyzer-spotless")
include("analyzer-spotless:sync")
include("analyzer-spotless:tool")
include("bench")
include("build-rules")
include("evals")
include("event-log")
include("gradle-agent")
include("harness-api")
include("harness-antigravity")
include("harness-claude")
include("harness-codex")
include("harness-devin")
include("harness-opencode")
include("harness-pi")
include("regression")
include("regression:extension")
include("regression:extension:sync")
include("regression:extension:tool")
include("serialization-marks")
include("sync")
include("worker")
include("worker-client")
