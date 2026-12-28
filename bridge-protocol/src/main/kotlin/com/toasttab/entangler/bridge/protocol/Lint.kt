package com.toasttab.entangler.bridge.protocol

import java.time.Duration

/** The worker's interface to Android lint. Calls using different environments may run concurrently. */
interface LintProtocol {
    /** Runs lint on the supplied content. Throws if lint didn't analyze that content because the report would be invalid. */
    fun analyze(request: LintRequest): LintReply

    /** Closes compiler environments unused for [idle] and returns the number closed. */
    fun trim(idle: Duration): Int

    /** Closes the compiler environments in [environments] that no request is using and returns the number closed. */
    fun release(environments: List<String>): Int

    /** Returns the number of open compiler environments. */
    fun count(): Int
}

/**
 * A request for lint to analyze one file and write its report to the location specified by [args].
 *
 * @property args lint command-line arguments
 * @property environment key identifying all inputs used to build the compiler environment
 * @property limit maximum number of compiler environments to keep
 * @property empty an existing empty directory
 * @property path file path as listed in the lint project
 * @property beside other Kotlin files in the module that lint reads as source instead of using their compiled classes
 * @property checkTestSources whether the build's lint options enable every check on test sources too
 * @property everyResource whether the lint project lists all XML files the module's cross-resource checks read
 * @property mergedManifest whether the lint project lists the merged manifest the build would produce for the module
 * @property sourceSet lint's name for the kind of source set the Kotlin file belongs to
 * @property resources directories lint searches for module resources when analyzing a Kotlin file
 * @property resourcesStamp identifier for the contents of [resources]
 * @property backported files listing the APIs the build desugars when core library desugaring is enabled
 */
class LintRequest(
    val args: List<String>,
    val environment: String,
    val limit: Int,
    val empty: String,
    val path: String,
    val content: String,
    val beside: List<LintSource>,
    val checkTestSources: Boolean,
    val everyResource: Boolean,
    val mergedManifest: Boolean,
    val sourceSet: String,
    val resources: List<String>,
    val resourcesStamp: String,
    val backported: List<String>,
)

/** The contents of the file at [path]. */
class LintSource(
    val path: String,
    val content: String
)

/**
 * The result of a lint run.
 *
 * @property exit lint's exit code
 * @property reused whether an earlier run built the compiler environment
 * @property mergedManifest whether a check read the module's merged manifest
 * @property gathered issues whose checks collected results for evaluation across the application's files
 * @property leftOut error-level issues skipped because their checks enumerate the module's files and this run includes only one
 *     file
 */
class LintReply(
    val exit: Int,
    val reused: Boolean,
    val mergedManifest: Boolean,
    val gathered: List<String>,
    val leftOut: List<String>,
)
