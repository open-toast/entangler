package com.toasttab.entangler.engine

import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.Worktree
import java.time.Duration

internal data class Finding(
    val analyzer: String,
    val rule: String,
    val message: String,
    val line: Int,
    val column: Int
)

internal enum class Outcome {
    OK,
    SKIPPED,

    /** A run with unreliable findings because the input failed to compile against the supplied classpath. */
    DEGRADED,
    FAILED,
}

internal class Analysis(
    val outcome: Outcome,
    val findings: List<Finding>,
    val note: String?,
    val took: Duration,
    val cached: Boolean,
    val cold: Boolean = false,
    val errors: List<Finding> = emptyList()
) {
    fun asCached(): Analysis =
        Analysis(outcome, findings, note, took, true, errors = errors)
}

internal class Target(
    val worktree: Worktree,
    val relPath: String,
    val content: String
) {
    val hash: String = sha256(content)
}

internal sealed interface Plan {
    /** A file outside the analyzer's scope. */
    data object NotApplicable : Plan

    class Skip(
        val code: String,
        val reason: String
    ) : Plan

    class Run(
        val fingerprint: String,
        val session: String?,
        val purpose: String?,
        val body: () -> Verdict
    ) : Plan
}

internal interface Analyzer {
    val id: String

    fun plan(target: Target): Plan

    /** Closes resources the analyzer keeps between requests if they've been unused for at least [idle]. */
    fun trim(idle: Duration) {
    }

    /** Returns a description of the resources the analyzer keeps between requests, or null if it keeps none. */
    fun kept(): String? =
        null
}

internal class Verdict(
    val outcome: Outcome,
    val findings: List<Finding>,
    val note: String? = null,
    val cold: Boolean = false,
    val errors: List<Finding> = emptyList()
)
