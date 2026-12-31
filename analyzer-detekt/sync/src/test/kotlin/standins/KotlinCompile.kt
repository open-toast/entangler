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

package org.jetbrains.kotlin.gradle.tasks

import org.gradle.api.DefaultTask
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Nested

interface KotlinJvmCompile : Task

abstract class KotlinCompile :
    DefaultTask(),
    KotlinJvmCompile {
    @get:Nested
    abstract val compilerOptions: CompilerOptions
    abstract val pluginClasspath: ConfigurableFileCollection
    abstract val pluginOptions: ListProperty<CompilerPluginConfig>
    abstract val libraries: ConfigurableFileCollection
    abstract val destinationDirectory: DirectoryProperty

    private val sourceFiles: ConfigurableFileCollection = project.objects.fileCollection()

    fun source(vararg sources: Any) {
        sourceFiles.from(*sources)
    }
}

interface CompilerOptions {
    val jvmTarget: Property<JvmTarget>
}

enum class JvmTarget(
    val target: String
) {
    JVM_17("17")
}

class CompilerPluginConfig(
    private val options: Map<String, List<SubpluginOption>>
) {
    fun allOptions(): Map<String, List<SubpluginOption>> =
        options
}

class SubpluginOption(
    val key: String,
    val value: String
)
