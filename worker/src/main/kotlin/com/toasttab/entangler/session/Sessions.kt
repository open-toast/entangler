package com.toasttab.entangler.session

import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal class Snapshot(val content: String, val hash: String, val analyses: Map<String, CompletableFuture<Analysis>>)

internal class FileState(val worktree: Worktree, val relPath: String) {
    var baseline: Snapshot? = null
    var baselineKnown = false
    var current: Snapshot? = null
    var edited = false

    val folded = HashSet<String>()

    val delivered = LinkedHashMap<String, Finding>()
}

internal class Session(val id: String, val harness: String) {
    val files = LinkedHashMap<Path, FileState>()
    var lastEvent = System.currentTimeMillis()
    var repoBaseline: CompletableFuture<Analysis?>? = null
    val repoDelivered = HashSet<String>()
}

internal class Sessions(private val idleLimitMillis: Long) {
    private val sessions = ConcurrentHashMap<String, Session>()

    val size: Int
        get() = sessions.size

    fun get(id: String, harness: String): Session {
        val now = System.currentTimeMillis()
        sessions.values.removeIf { now - it.lastEvent > idleLimitMillis }
        return sessions.computeIfAbsent(id) { Session(id, harness) }.also { it.lastEvent = now }
    }
}

internal fun signature(finding: Finding, lines: List<String>): String =
    "${finding.analyzer}|${finding.rule}|${finding.message}|${lines.getOrNull(finding.line - 1)?.trim().orEmpty()}"

internal fun keys(findings: List<Finding>, lines: List<String>): List<String> {
    val seen = HashMap<String, Int>()
    return findings.map { finding ->
        val base = signature(finding, lines)
        "$base#${seen.merge(base, 1, Int::plus)}"
    }
}

internal fun introduced(current: List<Finding>, currentText: String, baseline: List<Finding>, baselineText: String?): List<Finding> {
    val accounted = HashMap<String, Int>()
    val baselineLines = baselineText?.lines().orEmpty()
    for (finding in baseline) {
        accounted.merge(signature(finding, baselineLines), 1, Int::plus)
    }
    val lines = currentText.lines()
    return current.filter { finding ->
        val key = signature(finding, lines)
        val left = accounted[key] ?: 0
        if (left > 0) {
            accounted[key] = left - 1
        }
        left == 0
    }
}
