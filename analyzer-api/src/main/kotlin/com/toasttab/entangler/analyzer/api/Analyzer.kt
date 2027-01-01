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
import java.time.Duration
import java.time.Instant

/**
 * A problem reported by an analyzer. [line] and [column] are 1-based, or 0 when unknown.
 *
 * @property analyzer ID of the analyzer that reported the problem
 * @property rule the analyzer's name for the violated rule
 * @property message the analyzer's description of the problem
 */
data class Finding(
    val analyzer: String,
    val rule: String,
    val message: String,
    val line: Int,
    val column: Int
)

/** The outcome of an analyzer run. */
enum class Outcome {
    /** A completed run whose findings can be trusted. */
    OK,

    /** A skipped run for a file the analyzer covers. The verdict's note explains why. */
    SKIPPED,

    /** A run with unreliable findings because the input failed to compile against the supplied classpath. */
    DEGRADED,

    /** A run the analyzer couldn't finish. The verdict's note explains why. */
    FAILED,
}

/** A fact about the content that one analyzer establishes and others rely on for their findings. */
enum class Ground {
    /** Source free of conflict markers and partial rewrites left by commands. */
    SOURCE {
        override fun holds(outcome: Outcome): Boolean =
            outcome != Outcome.FAILED
    },

    /** Source that compiles against its module's classes. */
    COMPILES {
        override fun holds(outcome: Outcome): Boolean =
            outcome == Outcome.OK
    };

    /** Returns true if [outcome] confirms this ground for an analyzer that establishes it. */
    abstract fun holds(outcome: Outcome): Boolean
}

/** A Git checkout with a Gradle build. The worker only reads from the checkout. */
interface Checkout {
    /** The root directory of the checkout. */
    val root: Path
}

/**
 * A snapshot of a file. Analyzers read [content], never the file on disk.
 *
 * @property checkout the checkout containing the file
 * @property relPath the file's path relative to the checkout root
 * @property read whether the file was only read. A read alone shouldn't trigger Gradle because nobody edited the file or
 *     requested a check.
 */
class Target(
    val checkout: Checkout,
    val relPath: String,
    val content: String,
    val read: Boolean = false,
) {
    /** The SHA-256 hash of the UTF-8 bytes of [content], in hexadecimal. */
    val hash: String

    /** The size of [content] in bytes when encoded as UTF-8. */
    val bytes: Int

    init {
        val encoded = content.toByteArray()
        hash = sha256(encoded)
        bytes = encoded.size
    }
}

/** An analyzer's plan for a target before the run starts. */
sealed interface Plan {
    /** A file outside the analyzer's scope. */
    data object NotApplicable : Plan

    /**
     * An analysis that applies to the file but can't run. Use [code] to count skips by category and [reason] for the full
     * explanation.
     *
     * @property tasks the Gradle tasks listed in [reason] that build the missing inputs
     * @property sync whether the analyzer needs a build sync
     */
    class Skip(
        val code: String,
        val reason: String,
        val tasks: List<String> = emptyList(),
        val sync: Boolean = false,
    ) : Plan

    /**
     * A compiler session kept alive for reuse by later runs.
     *
     * @property name the worker's identifier for this session. A replacement gets a new identifier.
     * @property purpose the session's role, which stays the same when input changes force a replacement.
     * @property environments the names the analyzer uses for this run's compiler sessions. Pass these to
     *     [Analyzer.release].
     */
    class Session(
        val name: String,
        val purpose: String,
        val environments: List<String>
    )

    /**
     * A plan to run the analyzer on a file it supports.
     *
     * @property fingerprint identifies all inputs that affect the result except the file's contents
     * @property session the compiler session to keep for later runs, or null if none
     * @property body runs the analyzer and returns its verdict
     */
    class Run(
        val fingerprint: String,
        val session: Session?,
        val body: () -> Verdict
    ) : Plan
}

/** One of the repository's static analyzers running in the worker process. */
interface Analyzer {
    /** The analyzer name used in findings and the event log. */
    val id: String

    /**
     * Estimated run time relative to other analyzers. The worker starts the slowest analyzers first and tries the fastest
     * formatters first.
     */
    val cost: Int
        get() = 0

    /**
     * Returns the compile task classpath recorded at sync that the analyzer uses to check the target, or null if it uses
     * no compile task classpath.
     */
    fun against(target: Target): Against? =
        null

    /** Facts about the content that the analyzer's verdict establishes. */
    val establishes: Set<Ground>
        get() = emptySet()

    /**
     * Facts the analyzer can't establish itself but needs for its findings to be trusted. For each fact, every analyzer
     * that ran on the content and establishes that fact must confirm it.
     */
    val restsOn: Set<Ground>
        get() = setOf(Ground.SOURCE)

    /** The order in which the agent sees this analyzer's tasks relative to other analyzers' tasks, lowest rank first. */
    val rank: Int
        get() = cost

    /** The extent to which the analyzer reproduces the results of its Gradle tasks. */
    val standIn: StandIn
        get() = StandIn.Whole

    /** The tools the build resolved for this analyzer. */
    val tooling: Tooling
        get() = Tooling.None

    /** Plans analysis of [target] without running anything. */
    fun plan(target: Target): Plan

    /**
     * Returns true if writing [changed] alone could change the plan for [target]. The path is relative to the target's
     * checkout. Return true for every path the plan reads and any path the analyzer can't rule out.
     */
    fun reads(target: Target, changed: String): Boolean =
        true

    /** Returns the formatted version of [target] if the analyzer can format it. */
    fun format(target: Target): Formatting =
        Formatting.NotCovered

    /** Closes resources the analyzer keeps between requests if they've been unused for at least [idle]. */
    fun trim(idle: Duration) {
    }

    /** Closes unused compiler sessions named in [environments] and returns the number closed. Skips sessions in use by a run. */
    fun release(environments: Collection<String>): Int =
        0

    /** Returns a description of the resources the analyzer keeps between requests, or null if it keeps none. */
    fun kept(): String? =
        null
}

/** A provider registered in the analyzer module's `META-INF/services` so the worker can discover it. */
interface AnalyzerProvider {
    /** Parsers for the sections reported by the module's sync readers. */
    val sections: List<SectionParser>
        get() = emptyList()

    /** Returns the module's analyzers. They access worker services through [host]. */
    fun analyzers(host: Host): List<Analyzer>
}

/**
 * The result of one analyzer run.
 *
 * @property outcome how the run ended
 * @property findings the findings the analyzer reported
 * @property note what went wrong, or null if nothing went wrong
 * @property cold whether the run had to start a compiler session because none was available to reuse
 * @property errors compiler errors that prevented a type-resolving analyzer from running its rules, limited to errors a build
 *     would also report
 * @property unsettled whether inputs other than the file content changed during analysis, for example while a build rewrote a
 *     module's classes. Retrying once the inputs stop changing may give a complete result.
 * @property unbuilt source sets that declare names the compiler couldn't resolve and whose classes are missing or stale. For
 *     stale classes, [Unbuilt.behind] identifies the newer source file that declares the name.
 * @property against the source and size of the classpath used when type resolution failed, for the event log. Excludes all file
 *     contents.
 * @property compiler all compiler errors that prevented a type-resolving analyzer from running its rules, in file order. Only
 *     the errors a build would also report appear in [errors].
 * @property doubt a brief explanation of why a build might omit some errors in [compiler], or null if it would report them all
 * @property tasks the Gradle tasks named in [note] that build the analyzer's missing inputs
 * @property sync whether the analyzer needed a build sync
 * @property unchecked rules the build task checks that the analyzer couldn't check, or null if it checked them all
 * @property watch the class directory that changed or the classpath entry that disappeared during an [unsettled] run, or null
 *     if neither happened. Retrying once the path is stable may give a complete result.
 * @property whole whether the build task reports all of [findings], including any that were present before the edit
 * @property outrun whether the analyzer skipped the run because a file read during planning was written again before execution.
 *     The worker replans immediately. The run is also [unsettled] and stays that way if the same race exhausts the retries.
 * @property unanswered whether the analyzer skipped the run because a program queried during planning, such as git, didn't
 *     respond. The run is also [unsettled]. Replanning later may get a response.
 * @property settles the earliest time a new plan can proceed if there are no further writes, or null. Applies to an [unsettled]
 *     run skipped because [watch] changed too recently.
 */
class Verdict(
    val outcome: Outcome,
    val findings: List<Finding>,
    val note: String? = null,
    val cold: Boolean = false,
    val errors: List<Finding> = emptyList(),
    val unsettled: Boolean = false,
    val unbuilt: List<Unbuilt> = emptyList(),
    val against: String? = null,
    val compiler: List<Finding> = emptyList(),
    val doubt: String? = null,
    val tasks: List<String> = emptyList(),
    val sync: Boolean = false,
    val unchecked: Unchecked? = null,
    val watch: Path? = null,
    val whole: Boolean = false,
    val outrun: Boolean = false,
    val unanswered: Boolean = false,
    val settles: Instant? = null,
)

/**
 * Rules the build checks but the analyzer can't check in any file in the module.
 *
 * @property module the module directory relative to the checkout
 * @property rules the rule names in order
 * @property task the Gradle task that checks these rules, formatted for use in a sentence, or null if the
 *     sync didn't specify one
 */
data class Unchecked(
    val module: String,
    val rules: List<String>,
    val task: String?
)

/** The maximum number of characters to keep in a run's failure note. */
const val NOTE_LENGTH = 300

/** The analyzer name used to report compiler errors. */
const val COMPILER = "kotlin"
