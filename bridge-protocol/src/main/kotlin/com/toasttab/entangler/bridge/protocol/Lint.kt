package com.toasttab.entangler.bridge.protocol

import java.time.Duration

/** The worker's interface to Android lint. Calls using different environments may run concurrently. */
interface LintProtocol {
    fun analyze(request: LintRequest): LintReply

    /**
     * Closes compiler environments unused for [idle], then closes the least recently used environments until at most [keep] remain.
     * Returns the number closed.
     */
    fun trim(idle: Duration, keep: Int): Int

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
 */
class LintRequest(
    val args: List<String>,
    val environment: String,
    val limit: Int,
    val empty: String,
    val path: String,
    val content: String,
)

/**
 * The result of a lint run.
 *
 * @property exit lint's exit code
 * @property reused whether an earlier run built the compiler environment
 * @property served whether lint analyzed the supplied content. Discard the report if false.
 */
class LintReply(
    val exit: Int,
    val reused: Boolean,
    val served: Boolean,
)
