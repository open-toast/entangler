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

import com.diffplug.gradle.spotless.SpotlessExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/**
 * Configures Spotless to format the version catalog at [path], relative to the project directory. The license header
 * stays at the top of the file.
 */
fun Project.lintVersionCatalog(path: String) {
    pluginManager.apply("com.diffplug.spotless")

    configure<SpotlessExtension> {
        toml {
            target(path)
            versionCatalog()
            hashCommentedLicenseHeader(this@lintVersionCatalog)
        }
    }
}
