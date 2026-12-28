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
    id("entangler.tool-half")
}

val detektRuntime = toolClasspath("detektRuntime")
val compilerPlugin = toolClasspath("compilerPlugin")

dependencies {
    detektRuntime(libs.detekt.cli)
    compilerPlugin(libs.kotlin.allopen.compilerPlugin) {
        isTransitive = false
    }

    compileOnly(files(detektRuntime))

    testImplementation(files(detektRuntime))
}

sharedSources("tool-shared")
friendOf(detektRuntime, "detekt-core-")

fun Task.fixtures(arguments: MutableList<CommandLineArgumentProvider>) {
    val pluginJar: FileCollection = compilerPlugin
    inputs.files(pluginJar).withPropertyName("compilerPlugin").withNormalizer(ClasspathNormalizer::class)
    arguments.add(CommandLineArgumentProvider { listOf("-Dentangler.compilerPlugin=${pluginJar.singleFile}") })
}

tasks.test {
    fixtures(jvmArgumentProviders)
}

tasks.named<Mutate>("mutate") {
    fixtures(jvmArgumentProviders)
}
