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

package com.toasttab.entangler.analyzer.api

import java.nio.file.Path

class ManifestFacts(
    val packageName: String,
    val minSdk: String,
    val targetSdk: String,
    val merged: Path?,
    val root: Path,
    val sources: List<String>,
)

class LintOptions(
    val disabled: List<String>,
    val warningsAsErrors: Boolean,
    val checkTestSources: Boolean,
    val severities: Map<String, String>,
    val ignoreTestSources: Boolean,
    val ignoreTestFixtures: Boolean,
)

enum class SourceKind {
    MAIN,
    UNIT_TESTS,
    INSTRUMENTATION_TESTS,
    UNKNOWN_TEST,
    TEST_FIXTURES;

    /**
     * Whether lint treats these as test sources. Lint runs only test-specific checks on them unless the
     * build enables general checks for test sources.
     */
    val tests: Boolean
        get() = this == UNIT_TESTS || this == INSTRUMENTATION_TESTS || this == UNKNOWN_TEST
}

/**
 * Source set information the Gradle lint task supplies alongside the classpath, using the lint model's terminology.
 *
 * @property kind lint's source type for this source set
 * @property resources the module's resource directories, which lint searches only for main sources
 * @property annotations annotation archives for Android libraries on the classpath
 * @property desugaring the build's desugaring settings in lint's project format, or null for lint's defaults
 * @property backported files listing what the build desugars when core library desugaring is enabled
 * @property tests the module's test and test fixture source directories
 */
class SourceFacts(
    val kind: SourceKind,
    val resources: List<Path>,
    val annotations: List<Path>,
    val desugaring: String?,
    val backported: List<Path>,
    val tests: TestFolders,
)

/**
 * Test and test fixture source directories listed in the module's lint model, including directories that don't
 * exist.
 *
 * @property unit unit test source directories
 * @property instrumented instrumented test source directories
 * @property fixtures test fixture source directories
 */
class TestFolders(
    val unit: List<Path>,
    val instrumented: List<Path>,
    val fixtures: List<Path>,
) {
    companion object {
        /** An empty set of unit test, instrumented test and test fixture directories. */
        val NONE = TestFolders(emptyList(), emptyList(), emptyList())
    }
}

data class ModuleClasspath(
    val module: String,
    val test: Boolean,
    val android: Boolean,
    val boot: List<Path>,
    val entries: List<Path>,
    val friends: List<Path>,
    val compileTarget: String,
    val manifest: ManifestFacts?,
    val lint: LintOptions,
    val origin: Path,
    val stamp: String,
    val sources: List<Path>,
    val compiled: Long,
    val uses: List<String>,
    val modeled: Boolean,
    val checks: List<Path>,
    val variant: String,
    val library: Boolean,
    val facts: SourceFacts,
) {
    /** A hash of all inputs to the compiler session for this classpath. Worktrees that share build outputs have the same hash. */
    val identity: String = sha256(listOf(stamp, module, test, android, compileTarget, boot, entries, friends).joinToString("|"))

    fun of(variant: String, entries: List<Path>): ModuleClasspath =
        copy(variant = variant, entries = entries, stamp = "$stamp|$variant|${entries.hashCode()}")
}
