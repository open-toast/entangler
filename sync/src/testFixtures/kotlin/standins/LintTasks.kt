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

package com.android.build.gradle.internal.lint

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Nested

abstract class AndroidLintTask : DefaultTask() {
    @get:Nested
    abstract val lintTool: LintTool
}

abstract class AndroidLintTextOutputTask : DefaultTask()

abstract class AndroidLintGlobalTask : DefaultTask()

abstract class AndroidLintCopyReportTask : DefaultTask()

abstract class AndroidLintAnalysisTask : DefaultTask() {
    @get:Nested
    abstract val lintTool: LintTool
    abstract val lintModelDirectory: DirectoryProperty
}

abstract class LintTool {
    abstract val classpath: ConfigurableFileCollection
}

abstract class LintModelWriterTask : DefaultTask() {
    abstract val outputDirectory: DirectoryProperty
}
