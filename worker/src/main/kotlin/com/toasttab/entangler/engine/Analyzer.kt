package com.toasttab.entangler.engine

import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.security.MessageDigest

internal data class Finding(val analyzer: String, val rule: String, val message: String, val line: Int, val column: Int)

internal enum class Outcome {
    OK,
    SKIPPED,

    /** A run with unreliable findings because the input failed to compile against the supplied classpath. */
    DEGRADED,
    FAILED,
}

internal class Analysis(val outcome: Outcome, val findings: List<Finding>, val note: String?, val millis: Long, val cached: Boolean) {
    fun asCached(): Analysis =
        Analysis(outcome, findings, note, millis, true)
}

internal class Source(val relPath: String, val content: String) {
    val hash: String = sha256(content)
}

internal class Target(val worktree: Worktree, val relPath: String, val content: String, val context: List<Source> = emptyList()) {
    val hash: String = sha256(content)
    val fileName: String = relPath.substringAfterLast('/')
    val real: Path = worktree.root.resolve(relPath)

    val contextHash: String = if (context.isEmpty()) "" else sha256(context.joinToString("|") { "${it.relPath}:${it.hash}" })
}

internal sealed interface Plan {
    /** A file outside the analyzer's scope. */
    data object NotApplicable : Plan

    class Skip(val reason: String) : Plan

    class Run(val fingerprint: String, val body: () -> Analysis) : Plan
}

internal interface Analyzer {
    val id: String

    fun plan(target: Target): Plan
}

internal fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

internal fun stamp(vararg files: Path?): String =
    files.joinToString("|") { file ->
        val probe = file?.toFile()
        if (probe == null || !probe.exists()) "-" else "${probe.path}:${probe.lastModified()}:${probe.length()}"
    }

internal class Verdict(val outcome: Outcome, val findings: List<Finding>, val note: String? = null)

internal inline fun timed(block: () -> Verdict): Analysis {
    val start = System.nanoTime()
    val verdict = block()
    return Analysis(verdict.outcome, verdict.findings, verdict.note, (System.nanoTime() - start) / 1_000_000, false)
}
