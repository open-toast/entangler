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
val composePlugin = toolClasspath("composePlugin")
val composeRuntime = toolClasspath("composeRuntime")

dependencies {
    detektRuntime(libs.detekt.cli)
    compilerPlugin(libs.kotlin.allopen.compilerPlugin) {
        isTransitive = false
    }

    composePlugin(libs.kotlin.compose.compilerPlugin) {
        isTransitive = false
    }
    composeRuntime(libs.androidx.compose.runtime) {
        isTransitive = false
    }

    compileOnly(files(detektRuntime))

    testImplementation(files(detektRuntime))
}

sharedSources("tool-shared")
friendOf(detektRuntime, "detekt-core-")

fun Task.fixtures(arguments: MutableList<CommandLineArgumentProvider>) {
    val jars: Map<String, FileCollection> =
        mapOf("compilerPlugin" to compilerPlugin, "composePlugin" to composePlugin, "composeRuntime" to composeRuntime)
    jars.forEach { (name, jar) -> inputs.files(jar).withPropertyName(name).withNormalizer(ClasspathNormalizer::class) }
    arguments.add(CommandLineArgumentProvider { jars.map { (name, jar) -> "-Dentangler.$name=${jar.singleFile}" } })
}

tasks.test {
    fixtures(jvmArgumentProviders)
}

tasks.named<Mutate>("mutate") {
    fixtures(jvmArgumentProviders)
}
