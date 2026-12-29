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
 * @property resources the main source set's directories where lint looks for resources
 * @property annotations annotation archives for Android libraries on the classpath
 * @property desugaring the build's desugaring settings in lint's project format, or null for lint's defaults
 * @property backported files listing what the build desugars when core library desugaring is enabled
 * @property tests the module's test and test fixture source directories
 * @property withheld classpath entries the lint task omits for this source set. These include the module's resource
 *     classes and, when the main classes are present, the copy of those classes built for dependent modules. No entries
 *     are omitted if the lint model includes the resource classes in the source set's own outputs or in the library
 *     representing the module itself.
 */
class SourceFacts(
    val kind: SourceKind,
    val resources: List<Path>,
    val annotations: List<Path>,
    val desugaring: String?,
    val backported: List<Path>,
    val tests: TestFolders,
    val withheld: List<Path>,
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

/**
 * A source set missing from the classpath because no worktree in the repository has built its classes for a compatible
 * variant.
 *
 * @property module the directory of the module containing the source set
 * @property classes the build's name for the classes, such as `debug test fixtures`
 * @property sources the source directories in this set that exist on disk
 * @property task the path of the Gradle task that compiles the source set, or null if sync found none
 * @property build the root directory of the Gradle build containing the task, relative to the checkout, or an empty string
 *     for the checkout's own build
 * @property generated whether sync found an annotation processing task that generates sources for this set. Applies to unit
 *     tests, test fixtures and source sets without a lint model
 */
data class Unbuilt(
    val module: String,
    val classes: String,
    val sources: List<Path>,
    val task: String?,
    val build: String,
    val generated: Boolean = false,
) {
    /** The source set name formatted for use in a sentence. */
    val named: String = "the $classes of ${module.ifEmpty { "the root project" }}"

    /**
     * The compile task formatted for use in a sentence, or null if unknown. Includes the build directory for tasks outside the checkout's
     * own build.
     */
    val builder: String? = task?.let { if (build.isEmpty()) it else "$it in the build at $build" }
}

/**
 * The module's compile classpath, read from the lint model the Android Gradle plugin writes during a build.
 *
 * @property entries dependency classes and the module's own compiled classes, in classpath order
 * @property friends the module's compiled classes whose internal declarations these sources can access
 * @property stamp a value that changes when the lint model changes or a module from this repository on the classpath is rebuilt
 * @property sources the module's source directories whose declarations these sources can access
 * @property compiled the last compilation time of the module's own classes in epoch milliseconds, or 0 if they've never been
 *     compiled
 * @property uses the directories of other modules in the same build on the classpath
 * @property checks lint checks bundled with libraries on the classpath, which lint runs alongside the build's own checks
 * @property modeled whether a lint model covers these sources. Otherwise, the classpath combines the main sources' classpath
 *     with the entries sync found for this source set
 * @property variant the build's name for the variant these sources compile for
 * @property library whether the build treats the module as a library rather than an application or a module built into one
 * @property facts other inputs the Gradle lint task passes to lint for these sources, as recorded in the lint model
 * @property unbuilt source sets these sources compile against whose classes are missing from [entries]
 * @property stale Kotlin test fixture files newer than the classes in [entries] that replace a missing jar. For classes built in
 *     another worktree, only files that differ from that worktree's copy qualify
 * @property generates the source set containing these sources, built or unbuilt, if annotation processing generates sources for
 *     it, or null otherwise. Applies to unit tests, test fixtures and source sets without a lint model
 */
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
    val unbuilt: List<Unbuilt>,
    val stale: List<Path>,
    val generates: Unbuilt?,
) {
    /**
     * Returns a one-line summary for the event log when analysis fails, including the classpath origin and how many boot and
     * regular entries pass `exists`.
     */
    fun described(exists: (Path) -> Boolean): String =
        "$origin $variant, ${boot.count(exists)} of ${boot.size} boot and ${entries.count(exists)} of ${entries.size} entries there, " +
            "stamp ${sha256(stamp).take(STAMP_SHOWN)}"

    /** A hash of all inputs to the compiler session for this classpath. Worktrees that share build outputs have the same hash. */
    val identity: String = sha256(listOf(stamp, module, test, android, compileTarget, boot, entries, friends).joinToString("|"))

    fun of(variant: String, entries: List<Path>): ModuleClasspath =
        copy(variant = variant, entries = entries, stamp = "$stamp|$variant|${entries.hashCode()}")
}

private const val STAMP_SHOWN = 8
