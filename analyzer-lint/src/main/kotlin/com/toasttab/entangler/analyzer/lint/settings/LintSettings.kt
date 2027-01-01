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

package com.toasttab.entangler.analyzer.lint.settings

/**
 * Inputs for a single-file lint run.
 *
 * @property args lint's command line
 * @property report report destination specified on the command line
 * @property empty an existing empty directory
 * @property beside other Kotlin files in the module that lint reads as source in place of their compiled classes
 * @property checkTestSources whether the build's lint options enable every check for test sources too
 * @property everyResource whether the lint project lists every XML resource file the module's cross-resource checks read
 * @property manifestUnsure why the listed manifest might differ from the one the build would merge for the module, or null
 *     if they match
 * @property sourceSet lint's name for the Kotlin file's source type
 * @property resources directories lint searches for module resources when checking a Kotlin file
 * @property resourcesStamp identifier for the contents of [resources]
 * @property partial project directory for partial results when lint analyzes without [resources] and uses them at report
 *     time, as the build does for test sources and test fixtures. Null if one run handles both phases.
 * @property backported files listing what the build desugars when core library desugaring is enabled
 * @property folders test and test fixture source directories the lint project returns for a Kotlin file
 * @property model directory containing the build's lint model for the file's variant when the supplied compile classpath
 *     matches the model, or null if no such model was written
 * @property synced jars discovered on the build's compile classpath by sync since the lint model was written, which the
 *     model may omit
 * @property origin checkout path of the file under analysis when lint receives it at a different path
 */
class LintSettings(
    val args: List<String>,
    val report: String,
    val empty: String,
    val beside: List<LintSource>,
    val checkTestSources: Boolean,
    val everyResource: Boolean,
    val manifestUnsure: String?,
    val sourceSet: String,
    val resources: List<String>,
    val resourcesStamp: String,
    val partial: String?,
    val backported: List<String>,
    val folders: LintFolders,
    val model: String?,
    val synced: List<String>,
    val origin: String,
)

/**
 * Test and test fixture source directories the build's lint task supplies for a module.
 *
 * @property unitTests unit test source directories
 * @property instrumentedTests instrumented test source directories
 * @property testFixtures test fixture source directories
 */
class LintFolders(
    val unitTests: List<String>,
    val instrumentedTests: List<String>,
    val testFixtures: List<String>,
)

/** The [content] of the file at [path]. */
class LintSource(
    val path: String,
    val content: String
)
