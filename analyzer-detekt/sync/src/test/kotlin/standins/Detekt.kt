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

@file:Suppress("InvalidPackageDeclaration", "AbstractClassCanBeInterface")

package dev.detekt.gradle

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.SourceTask

abstract class Detekt : SourceTask() {
    abstract val detektClasspath: ConfigurableFileCollection
    abstract val pluginClasspath: ConfigurableFileCollection
    abstract val libraries: ConfigurableFileCollection
    abstract val config: ConfigurableFileCollection
    abstract val baseline: RegularFileProperty
    abstract val buildUponDefaultConfig: Property<Boolean>
    abstract val jvmTarget: Property<String>
    abstract val languageVersion: Property<String>
    abstract val apiVersion: Property<String>
    abstract val freeCompilerArgs: ListProperty<String>
    abstract val optIn: ListProperty<String>
    internal abstract val explicitApi: Property<String>
}

abstract class DetektExtension {
    abstract val toolVersion: Property<String>
}
