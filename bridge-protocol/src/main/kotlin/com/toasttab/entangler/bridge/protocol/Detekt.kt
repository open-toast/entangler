package com.toasttab.entangler.bridge.protocol

import java.time.Duration

/** The worker's interface to detekt. Calls may overlap. */
interface DetektProtocol {
    fun analyze(request: DetektRequest): DetektReply

    /**
     * Closes setups unused for [idle] and returns the number closed. Applies only to setups with type resolution when
     * `full` is true and only to those without it otherwise.
     */
    fun trim(full: Boolean, idle: Duration): Int

    /**
     * Closes the setups in [setups] that no request is using and returns the number closed. Set `full` to true for setups with
     * type resolution or false for those without it.
     */
    fun release(full: Boolean, setups: List<String>): Int

    /** Returns the number of open setups with type resolution if `full` is true, or without it otherwise. */
    fun count(full: Boolean): Int
}

/**
 * A request for detekt to analyze one file.
 *
 * @property setup cache key for the configuration, rule jars and classpath. Requests with the same key share the setup
 *     once built.
 * @property limit maximum number of setups of this kind to keep
 * @property full whether to enable type resolution
 * @property errorsOnly whether to skip all rules and report only syntax and compiler errors. Requires type resolution.
 * @property basePath checkout root
 * @property beside current sources of other files in the module. detekt resolves references against these before searching
 *     the classpath.
 * @property plugins rule jars
 * @property pluginsName identifier for the contents of the rule jars
 * @property jvmTarget JVM target, or null to use detekt's default
 * @property baseline baseline listing findings to suppress, or null for no baseline
 */
class DetektRequest(
    val setup: String,
    val limit: Int,
    val full: Boolean,
    val errorsOnly: Boolean,
    val basePath: String,
    val relPath: String,
    val content: String,
    val beside: List<DetektSource>,
    val configs: List<String>,
    val buildUponDefaultConfig: Boolean,
    val plugins: List<String>,
    val pluginsName: String,
    val classpath: List<String>,
    val friends: List<String>,
    val jvmTarget: String?,
    val baseline: String?,
)

/** Contents of the file at [relPath] relative to the checkout root. */
class DetektSource(
    val relPath: String,
    val content: String
)

/**
 * The results of running detekt on one file.
 *
 * @property issues unsuppressed findings that rules report as errors
 * @property errors the file's syntax error or all its compiler errors. With type resolution enabled, detekt returns no issues if
 *     it finds any of these errors.
 * @property reused whether an earlier request built the setup
 */
class DetektReply(
    val issues: List<DetektIssue>,
    val errors: List<CompileError>,
    val reused: Boolean,
)

data class DetektIssue(
    val rule: String,
    val message: String,
    val line: Int,
    val column: Int,
)

/**
 * A compiler error and its location in the source file.
 *
 * @property kind the compiler's error name, or [SYNTAX] if the file doesn't parse
 */
data class CompileError(
    val line: Int,
    val column: Int,
    val message: String,
    val kind: String,
) {
    companion object {
        const val SYNTAX = "SYNTAX"
    }
}
