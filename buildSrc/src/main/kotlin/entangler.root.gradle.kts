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

lintKotlin("buildSrc", "tool-shared")
lintVersionCatalog("gradle/libs.versions.toml")
licenseHeaders(
    blockCommented = listOf("sync/*.gradle", "regression/todo/**/*.kt", "regression/todo/**/*.kts"),
    hashCommented =
    listOf(
        "bin/entangle*",
        "bench/*.sh",
        "gradle.properties",
        "config/detekt.yml",
        "regression/todo/gradle.properties",
        "regression/todo/config/*.yml"
    )
)
buildCoverage(tests = "0.995", all = "0.995")
