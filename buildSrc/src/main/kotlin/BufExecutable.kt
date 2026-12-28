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
import org.gradle.api.artifacts.Configuration

/** Creates a configuration named [name] that resolves the buf executable for this machine using the version in the catalog. */
fun Project.bufExecutable(name: String): Configuration {
    val platform = if (System.getProperty("os.name").startsWith("Mac")) "osx" else "linux"
    val chip = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "aarch_64" else "x86_64"
    val configuration = configurations.create(name) { isCanBeConsumed = false }
    dependencies.add(name, "build.buf:buf:${catalog.version("buf")}:$platform-$chip@exe")
    return configuration
}
