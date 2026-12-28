package com.toasttab.entangler.bridge.protocol

/** The worker's interface for applying one Spotless format per call. Calls may run concurrently. */
interface SpotlessProtocol {
    fun format(request: SpotlessRequest): SpotlessReply
}

/**
 * A request to apply a Spotless format to one file.
 *
 * @property path the file's real path
 * @property root checkout containing the file
 * @property ending line ending to use in the formatted file
 * @property steps formatting steps in execution order
 * @property configs additional settings files that steps may read for this file, keyed by path with an identifier for each file's
 *     current contents. Excludes files the steps name explicitly.
 */
class SpotlessRequest(
    val content: String,
    val path: String,
    val root: String,
    val ending: String,
    val steps: List<Step>,
    val configs: Map<String, String>,
) {
    /**
     * A Spotless formatting step and the files it needs.
     *
     * @property bytes the step serialized during sync
     * @property local a map from each checkout-relative path the step references to the file to read in its place
     * @property file the path to a file containing the supplied content if the step reads its input from disk, or null otherwise
     */
    class Step(
        val name: String,
        val id: String,
        val bytes: ByteArray,
        val local: Map<String, String>,
        val file: String?,
    )
}

sealed interface SpotlessReply

/**
 * The result of applying a Spotless format.
 *
 * @property content formatted file contents
 * @property changed names of the steps that changed the file
 * @property lints problems the steps reported but couldn't fix, with locations in [content]
 * @property failed steps that couldn't process the file contents at all
 */
class SpotlessFormatted(
    val content: String,
    val changed: List<String>,
    val lints: List<SpotlessLint>,
    val failed: List<SpotlessFailure>,
) : SpotlessReply

/** The [reason] Spotless couldn't read a formatting step. Spotless skipped the entire format. */
class SpotlessUnreadable(
    val reason: String,
) : SpotlessReply

data class SpotlessLint(
    val line: Int,
    val code: String,
    val detail: String,
)

data class SpotlessFailure(
    val step: String,
    val reason: String,
)
