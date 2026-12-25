package com.toasttab.entangler.bridge.protocol

import java.time.Duration

/** The worker's interface to detekt. Calls may overlap. */
interface DetektProtocol {
    fun analyze(request: DetektRequest): DetektReply

    /**
     * Closes setups unused for [idle], then closes the least recently used setups until at most [keep] remain. Returns the number closed.
     * Applies only to setups with type resolution when `full` is true and only to those without it otherwise.
     */
    fun trim(full: Boolean, idle: Duration, keep: Int): Int

    /** Returns the number of open setups with type resolution if `full` is true, or without it otherwise. */
    fun count(full: Boolean): Int
}

/**
 * A request for detekt to analyze one file.
 *
 * @property setup cache key for the configuration, rule jars and classpath. Requests with the same key share the
 *     setup once built.
 * @property limit maximum number of setups of this kind to keep
 * @property full whether to enable type resolution
 * @property basePath checkout root
 * @property plugins rule jars
 * @property pluginsName identifier for the contents of the rule jars
 * @property jvmTarget JVM target, or null to use detekt's default
 * @property baseline baseline listing findings to suppress, or null for no baseline
 */
class DetektRequest(
    val setup: String,
    val limit: Int,
    val full: Boolean,
    val basePath: String,
    val relPath: String,
    val content: String,
    val configs: List<String>,
    val buildUponDefaultConfig: Boolean,
    val plugins: List<String>,
    val pluginsName: String,
    val classpath: List<String>,
    val friends: List<String>,
    val jvmTarget: String?,
    val baseline: String?,
)

/**
 * The results of running detekt on one file.
 *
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
    val severity: String,
    val suppressed: Boolean,
)

data class CompileError(
    val line: Int,
    val column: Int,
    val message: String,
)
