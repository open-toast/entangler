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

package com.toasttab.entangler.analyzer.api.tool

import java.time.Duration

/**
 * The part of an analyzer that runs the tool's code in an isolated class loader with the tool's jars. The other half plans
 * runs in the worker's class loader and calls this interface. Both halves load the interface and its types from the worker.
 * Calls may overlap.
 *
 * Register the implementation in the jar's `META-INF/services` and provide a no-argument constructor. The worker closes
 * [AutoCloseable] implementations when it closes their class loader.
 *
 * @param S tool-specific request settings in a separate package that both halves load from the worker
 */
interface ToolHalf<S> {
    /** Analyzes the supplied content. Throws if the tool didn't analyze it. */
    fun analyze(request: ToolRequest<S>): ToolReply

    /** Closes environments unused for at least [idle] and returns the number closed. */
    fun trim(idle: Duration): Int

    /** Closes the environments listed in [environments] that no request is using and returns the number closed. */
    fun release(environments: List<String>): Int

    /** Returns the number of live environments. */
    fun count(): Int
}

/**
 * A request to analyze one file.
 *
 * @property path file path presented to the tool
 * @property content file contents to analyze, regardless of what's on disk
 * @property checkout checkout containing the file
 * @property environment name of the state the tool retains between requests. Requests with the same name share that
 *     state once it's built. Empty if the tool keeps no named state.
 * @property limit maximum number of environments to keep
 * @property settings additional settings in the tool's own format
 */
class ToolRequest<S>(
    val path: String,
    val content: String,
    val checkout: String,
    val environment: String,
    val limit: Int,
    val settings: S,
)

/** The tool's assessment of how reliable its reply is. */
class ToolOutcome private constructor(
    private val name: String
) {
    override fun toString(): String =
        name

    companion object {
        /** A reliable report of the tool's findings for the file. */
        @JvmField
        val TOLD = ToolOutcome("TOLD")

        /** An inconclusive run. The findings are unreliable, and the accompanying note explains why. */
        @JvmField
        val UNSURE = ToolOutcome("UNSURE")

        /** An outcome indicating that the tool couldn't analyze the file. The note explains why. */
        @JvmField
        val UNABLE = ToolOutcome("UNABLE")
    }
}

/**
 * A tool's analysis result for one file.
 *
 * @property outcome whether the tool could analyze the file and whether the result is reliable
 * @property note why the result is unreliable, why analysis failed, or what the tool left unchecked
 * @property findings the issues the tool reported in the file
 * @property errors the file's syntax error or all its compiler errors
 * @property rewrite the formatted file, or null if the tool doesn't format files
 * @property reused whether an earlier request built the analysis environment
 * @property unchecked the rules the tool couldn't run, also listed in the note
 * @property doubt why a build might not report the [errors], or null if the tool knows of no reason
 * @property apart compiler errors from analyzing the file with all the other files when it compiles with fewer of them. The
 *     rest of the result comes from the successful retry.
 */
class ToolReply(
    val outcome: ToolOutcome,
    val note: String?,
    val findings: List<ToolFinding>,
    val errors: List<CompileError>,
    val rewrite: Rewrite?,
    val reused: Boolean,
    val unchecked: List<String>,
    val doubt: String?,
    val apart: List<CompileError>,
) {
    /** Keep this overload. The tool half cannot link a call that uses a default argument across class loaders. */
    constructor(
        outcome: ToolOutcome,
        note: String?,
        findings: List<ToolFinding>,
        errors: List<CompileError>,
        rewrite: Rewrite?,
        reused: Boolean,
        unchecked: List<String>,
        doubt: String?,
    ) : this(outcome, note, findings, errors, rewrite, reused, unchecked, doubt, emptyList())

    /** Keep this overload. The tool half cannot link a call that uses a default argument across class loaders. */
    constructor(
        outcome: ToolOutcome,
        note: String?,
        findings: List<ToolFinding>,
        errors: List<CompileError>,
        rewrite: Rewrite?,
        reused: Boolean,
        unchecked: List<String>,
    ) : this(outcome, note, findings, errors, rewrite, reused, unchecked, null)

    /** Keep this overload. The tool half cannot link a call that uses a default argument across class loaders. */
    constructor(
        outcome: ToolOutcome,
        note: String?,
        findings: List<ToolFinding>,
        errors: List<CompileError>,
        rewrite: Rewrite?,
        reused: Boolean,
    ) : this(outcome, note, findings, errors, rewrite, reused, emptyList())
}

/**
 * An issue reported by a tool.
 *
 * @property rule the tool's name for the violated rule
 * @property message the tool's description of the finding
 * @property file the file name reported by the tool
 * @property line the line number, 1-based or 0 if unknown. The same convention applies to [column].
 * @property severity the severity label reported by the tool
 */
data class ToolFinding(
    val rule: String,
    val message: String,
    val file: String,
    val line: Int,
    val column: Int,
    val severity: String,
)

/**
 * A compilation error at [line] and [column].
 *
 * @property message the compiler's error message
 * @property kind the compiler's error name, or [SYNTAX] if the file fails to parse
 * @property library whether an unresolved name is declared by a library on the file's classpath where the file would look
 *     for it, or inherited by an enclosing class. False if the tool wasn't asked to check.
 */
data class CompileError(
    val line: Int,
    val column: Int,
    val message: String,
    val kind: String,
    val library: Boolean,
) {
    /** Keep this overload. The tool half cannot link a call that uses a default argument across class loaders. */
    constructor(line: Int, column: Int, message: String, kind: String) : this(line, column, message, kind, false)

    companion object {
        /** The error [kind] for a file that fails to parse. */
        const val SYNTAX = "SYNTAX"
    }
}

/**
 * A formatted file and the tool components that changed it.
 *
 * @property content the file contents after formatting
 * @property by the names of the tool components that changed the file
 */
class Rewrite(
    val content: String,
    val by: List<String>,
)
