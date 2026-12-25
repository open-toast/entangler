package com.toasttab.entangler.engine

import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path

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
    val micros: Long,
    val cached: Boolean,
    val cold: Boolean = false
) {
    fun asCached(): Analysis =
        Analysis(outcome, findings, note, micros, true)
}

internal class Source(
    val relPath: String,
    val content: String
) {
    val hash: String = sha256(content)
}

internal class Target(
    val worktree: Worktree,
    val relPath: String,
    val content: String,
    val context: List<Source> = emptyList(),
    val verify: Boolean = false
) {
    val hash: String = sha256(content)
    val fileName: String = relPath.substringAfterLast('/')
    val real: Path = worktree.root.resolve(relPath)

    val contextHash: String = if (context.isEmpty()) "" else sha256(context.joinToString("|") { "${it.relPath}:${it.hash}" })
}

internal enum class EnginePath {
    BRIDGE,

    CLI,

    VERIFY,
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
        val lane: String?,
        val purpose: String?,
        val body: () -> Analysis
    ) : Plan
}

internal interface Analyzer {
    val id: String

    fun plan(target: Target): Plan

    fun trim(idleMillis: Long, keep: Int) {
    }

    /** Returns a description of the resources the analyzer keeps between requests, or null if it keeps none. */
    fun kept(): String? =
        null
}

internal class Verdict(
    val outcome: Outcome,
    val findings: List<Finding>,
    val note: String? = null,
    val cold: Boolean = false
)

internal inline fun timed(block: () -> Verdict): Analysis {
    val start = System.nanoTime()
    val verdict = block()
    return Analysis(verdict.outcome, verdict.findings, verdict.note, (System.nanoTime() - start) / 1_000, false, verdict.cold)
}
