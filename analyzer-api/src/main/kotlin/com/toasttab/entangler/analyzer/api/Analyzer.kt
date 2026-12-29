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

data class Finding(
    val analyzer: String,
    val rule: String,
    val message: String,
    val line: Int,
    val column: Int
)

/** The outcome of an analyzer run. */
enum class Outcome {
    OK,
    SKIPPED,

    /** A run with unreliable findings because the input failed to compile against the supplied classpath. */
    DEGRADED,
    FAILED,
}

/** A fact about the content that one analyzer establishes and others rely on for their findings. */
enum class Ground {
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
    val root: Path
}

class Target(
    val checkout: Checkout,
    val relPath: String,
    val content: String
) {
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

    class Skip(
        val code: String,
        val reason: String
    ) : Plan

    class Session(
        val name: String,
        val purpose: String,
        val environments: List<String>
    )

    class Run(
        val fingerprint: String,
        val session: Session?,
        val body: () -> Verdict
    ) : Plan
}

/** One of the repository's static analyzers running in the worker process. */
interface Analyzer {
    val id: String

    /**
     * Estimated run time relative to other analyzers. The worker starts the slowest analyzers first and tries the fastest
     * formatters first.
     */
    val cost: Int
        get() = 0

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

    fun plan(target: Target): Plan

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
 * @property errors compiler errors that prevented a type-resolving analyzer from running its rules, limited to errors a build
 *     would also report
 * @property unsettled whether inputs other than the file content changed during analysis, for example while a build rewrote a
 *     module's classes. Retrying once the inputs stop changing may give a complete result.
 * @property unbuilt source sets that declare names the compiler couldn't resolve and whose classes haven't been built
 * @property against the source and size of the classpath used when type resolution failed, for the event log. Excludes all
 *     file contents.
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
)

/** The maximum number of characters to keep in a run's failure note. */
const val NOTE_LENGTH = 300

const val COMPILER = "kotlin"
