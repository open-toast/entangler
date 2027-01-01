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

/**
 * Manifest information for lint in an Android module.
 *
 * @property packageName the package of the module's code according to the lint model
 * @property minSdk the lowest supported Android API level in the lint model
 * @property targetSdk the target Android API level in the lint model
 * @property merged where the build that wrote the lint model puts the merged manifest, even if it hasn't merged the manifests yet
 * @property root the checkout where that build ran
 * @property sources module-relative paths to the manifests the build merges for the main sources, including paths to missing files
 */
class ManifestFacts(
    val packageName: String,
    val minSdk: String,
    val targetSdk: String,
    val merged: Path?,
    val root: Path,
    val sources: List<String>,
)

/**
 * Lint settings from the module's build-generated lint model.
 *
 * @property disabled IDs of disabled checks
 * @property warningsAsErrors whether lint reports warnings as errors
 * @property checkTestSources whether lint runs all checks on test sources
 * @property severities severity overrides by check ID
 * @property ignoreTestSources whether lint skips test sources
 * @property ignoreTestFixtures whether lint skips test fixtures
 */
class LintOptions(
    val disabled: List<String>,
    val warningsAsErrors: Boolean,
    val checkTestSources: Boolean,
    val severities: Map<String, String>,
    val ignoreTestSources: Boolean,
    val ignoreTestFixtures: Boolean,
)

/** The kind of source code in a source set, using lint's terminology. */
enum class SourceKind {
    /** The module's main sources. */
    MAIN,

    /** Tests that run on the build machine. */
    UNIT_TESTS,

    /** Tests that run on a device. */
    INSTRUMENTATION_TESTS,

    /** Tests the lint model lists without specifying whether they're unit or instrumentation tests. */
    UNKNOWN_TEST,

    /** Sources shared by this module's tests and tests in other modules. */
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
 * @property behind the checkout-relative path of a source file and the name it declares that the compiler couldn't resolve
 *     against stale classes, formatted as `<file>, which declares <name>`. Null if the classes are missing from the
 *     classpath
 */
data class Unbuilt(
    val module: String,
    val classes: String,
    val sources: List<Path>,
    val task: String?,
    val build: String,
    val generated: Boolean = false,
    val behind: String? = null,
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
 * A source set whose compiled classes are on the classpath.
 *
 * @property set the source set, including its source directories and Kotlin compile task
 * @property compiled the latest possible compilation time for these classes, in epoch milliseconds
 * @property root the checkout where the build compiled the classes
 * @property inputs the build inputs from [madeFrom] if the classpath files for this source set identify exactly one Kotlin
 *     compile task whose sources sync read, or null otherwise
 * @property oldest the modification time of the oldest classpath file for this source set, in epoch milliseconds. The classes
 *     exclude any changes made after that time.
 * @property held the classpath files for this source set, or an empty collection if the files are unknown
 */
data class Built(
    val set: Unbuilt,
    val compiled: Long,
    val root: Path,
    val inputs: List<Path>? = null,
    val oldest: Long = compiled,
    val held: List<Held> = emptyList(),
)

/**
 * A jar or class directory on the classpath containing a source set's compiled classes.
 *
 * @property path the path to the jar or class directory
 * @property written the cutoff time in epoch milliseconds. The classes exclude source changes made after this time. For a
 *     jar, this is its write time. For a directory, it's the last compiler run or the write time of the oldest class file.
 * @property writer the Gradle task path recorded by sync, or null if no sync identified the task that writes this entry
 */
data class Held(
    val path: Path,
    val written: Long,
    val writer: String?,
)

/**
 * A class on the classpath that the build generates from a module's resources.
 *
 * @property set the class name used in messages, such as `release resource class`, the existing resource directories
 *     it draws from, and the task that generates it
 * @property jar the classpath jar containing the class
 */
data class ResourceClass(
    val set: Unbuilt,
    val jar: Path
)

/**
 * The module's compile classpath, read from the lint model the Android Gradle plugin writes during a build.
 *
 * @property module the module directory relative to the checkout
 * @property test whether lint should treat these sources as tests
 * @property android whether the Android Gradle plugin builds the module for Android rather than as a plain JVM library
 * @property boot the platform jars these sources compile against
 * @property entries dependency classes and the module's own compiled classes, in classpath order
 * @property friends classpath entries whose internal declarations these sources can access. These include the source set's own
 *     classes and classes from other source sets in this module that the Kotlin compile task lists as friends. If sync didn't
 *     read the friend list, the default is the module's main classes and the source set's own classes
 * @property compileTarget the Android SDK the module compiles against, as named in the lint model, or an empty string if
 *     unspecified
 * @property manifest manifest information lint needs, or null if the model provides none
 * @property lint the lint settings the build wrote to the model
 * @property origin the directory the lint model was read from
 * @property stamp a value that changes when the lint model changes, a module from this repository on the classpath is rebuilt,
 *     or a file in a class directory in [entries] is added, removed or rewritten
 * @property sources the module's source directories whose declarations these sources can access
 * @property compiled the last compilation time of the module's own classes in epoch milliseconds, or 0 if they've never been
 *     compiled
 * @property uses the directories of other modules in the same build on the classpath
 * @property modeled whether a lint model covers these sources. Otherwise, the classpath combines the main sources' classpath
 *     with the entries sync found for this source set
 * @property checks lint checks bundled with libraries on the classpath, which lint runs alongside the build's own checks
 * @property variant the build's name for the variant these sources compile for
 * @property library whether the build treats the module as a library rather than an application or a module built into one
 * @property facts other inputs the Gradle lint task passes to lint for these sources, as recorded in the lint model
 * @property unbuilt source sets these sources compile against whose classes are missing from [entries]
 * @property stale Kotlin test fixture files newer than the classes in [entries] that replace a missing jar. For classes built
 *     in another worktree, only files that differ from that worktree's copy qualify
 * @property generates the source set containing these sources, built or unbuilt, if annotation processing generates sources
 *     for it, or null otherwise. Applies to unit tests, test fixtures and source sets without a lint model
 * @property classes the contents of the class directories in [entries] when the classpath was read
 * @property built other source sets in this build with classes in [entries] and known compilation times, including those in
 *     this module and its dependencies
 * @property resources resource classes in [entries] from this module and its dependencies for which sync identified the
 *     generating task
 * @property assumed the final sentence of a note, or null if no assumption was needed. For a source set without a lint model,
 *     it gives the assumed source location when sync didn't provide one
 * @property task the Kotlin compile task that supplied the classpath during sync, or null if the classpath came from a lint
 *     model
 * @property inputs all inputs used to build the module's own classes, as reported by [madeFrom] for [task], or null if sync
 *     didn't read the task's sources
 * @property itself the source set containing these sources and the compilation time of its classes in [entries], or null if
 *     the classes are missing or the source set is unknown
 * @property absent jars in [entries] under this checkout that were missing when the classpath was read
 * @property vanished jars in [absent] that existed the previous time the classpath was read
 * @property unsure one reason per source set whose classes in [entries] can't be compared with their inputs. Either the
 *     compilation time is unknown or sync didn't read the inputs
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
    val classes: ClassListing,
    val built: List<Built>,
    val resources: List<ResourceClass>,
    val assumed: String?,
    val task: String? = null,
    val inputs: List<Path>? = null,
    val itself: Built? = null,
    val absent: List<Path> = emptyList(),
    val vanished: List<Path> = emptyList(),
    val unsure: List<String> = emptyList(),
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

    /**
     * Returns a copy of this classpath for [variant], which compiles against [entries]. The [gained] listing covers the
     * class directories in [entries] missing from this classpath.
     */
    fun of(variant: String, entries: List<Path>, gained: ClassListing): ModuleClasspath =
        copy(
            variant = variant,
            entries = entries,
            stamp = "$stamp|$variant|${entries.hashCode()}|${gained.contents}",
            classes = classes + gained
        )
}

/**
 * Returns the paths to check for inputs newer than a source set's compiled classes. Includes the [sources] that sync read
 * from the compile task and their parent directories strictly inside [module] and outside its `build` directory. The parent
 * directories cover inputs to code generation stored alongside the sources.
 *
 * Omits paths already covered by another path and the module's build script. Sync picks up classpath changes from the
 * script.
 */
fun madeFrom(module: Path, sources: List<Path>): List<Path> {
    val made = module.resolve(BUILD_DIRECTORY)
    val holding =
        sources
            .filter { it.startsWith(module) && !it.startsWith(made) }
            .mapNotNull { it.parent }
            .filter { it != module && it.startsWith(module) }
    val all = (sources + holding).distinct()
    return all.filter { path -> all.none { it != path && path.startsWith(it) } }
}

/** The label for findings a verdict leaves unchecked when [ModuleClasspath.unsure] lists a reason. */
const val UNCOMPARED_FINDINGS = "findings that depend on classes that may be behind their sources"

private const val STAMP_SHOWN = 8
private const val BUILD_DIRECTORY = "build"
