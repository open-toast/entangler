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
 * Lint settings for one file.
 *
 * @property args lint's command-line arguments
 * @property report the report destination specified on the command line
 * @property empty an existing empty directory
 * @property beside other Kotlin files in the module that lint reads as source instead of using their compiled classes
 * @property checkTestSources whether the build's lint options enable every check for test sources
 * @property everyResource whether the lint project lists all XML files the module's cross-resource checks read
 * @property manifestUnsure why the project's manifest might differ from the one the build would merge for the module, or
 *     null if they match
 * @property sourceSet lint's name for the Kotlin file's source type
 * @property resources the directories lint searches for module resources when analyzing a Kotlin file
 * @property resourcesStamp an identifier for the contents of [resources]
 * @property partial the directory for partial results when lint analyzes the file without [resources] and uses them later
 *     for reporting, as the build does for tests and test fixtures. Null if lint does both in one run.
 * @property backported files listing the APIs the build desugars when core library desugaring is enabled
 * @property folders the test and test fixture source directories the lint project reports for a Kotlin file
 * @property model the directory containing the build's lint model for the file's variant when lint uses the model's compile
 *     classpath, or null if the build wrote no model
 * @property synced compile classpath jars found by a sync after the build wrote the lint model. The model may omit them.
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
