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

class SourceFacts(
    val kind: SourceKind,
    val resources: List<Path>,
    val annotations: List<Path>,
    val desugaring: String?,
    val backported: List<Path>,
)

class ModuleClasspath(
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
        ModuleClasspath(
            module,
            test,
            android,
            boot,
            entries,
            friends,
            compileTarget,
            manifest,
            lint,
            origin,
            "$stamp|$variant|${entries.hashCode()}",
            sources,
            compiled,
            uses,
            modeled,
            checks,
            variant,
            library,
            facts,
        )
}
