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
    id("dev.detekt")
}

android {
    namespace = "com.example.stall"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.example.stall"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    flavorDimensions += "site"

    productFlavors {
        create("harbor") {
            dimension = "site"
        }
        create("meadow") {
            dimension = "site"
        }
    }

    buildTypes {
        create("audit") {
            initWith(getByName("debug"))
        }
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(isolated.rootProject.projectDirectory.file("config/detekt.yml"))
}

tasks.named("check") {
    dependsOn("detektMain")
}
