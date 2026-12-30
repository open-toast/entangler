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

package com.android.build.gradle.internal.res

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property

abstract class GenerateLibraryRFileTask : DefaultTask() {
    abstract val rClassOutputJar: RegularFileProperty
    abstract val nonTransitiveRClass: Property<Boolean>
    lateinit var variantName: String
}

abstract class LinkApplicationAndroidResourcesTask : DefaultTask() {
    abstract val rClassOutputJar: RegularFileProperty
    lateinit var variantName: String
}
