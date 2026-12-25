package com.toasttab.entangler.session

import com.github.benmanes.caffeine.cache.Caffeine
import com.github.benmanes.caffeine.cache.Ticker
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.workspace.TreeState
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.locks.ReentrantLock

internal class Snapshot(
    val content: String,
    val hash: String,
    val wiring: Wiring,
    val analyses: Map<String, CompletableFuture<Analysis>>
)

internal class FileState(
    val worktree: Worktree,
    val relPath: String
) {
    var baseline: Snapshot? = null
    var baselineKnown = false
    var current: Snapshot? = null
    var edited = false

    val folded = mutableSetOf<String>()

    val delivered = mutableMapOf<String, Finding>()
}

internal class Survey(
    val tree: TreeState?,
    val changed: Map<String, String?>
)

internal class Checkout(
    val worktree: Worktree
) {
    var commit: String? = null

    var survey: CompletableFuture<Survey>? = null

    var repoBaseline: CompletableFuture<Analysis?>? = null
}

internal class Session(
    val id: String,
    val harness: String
) {
    val turn = ReentrantLock()
    val files = mutableMapOf<Path, FileState>()

    @Volatile
    var lastEvent = 0L
    val repoDelivered = mutableSetOf<String>()

    val reviewed = mutableSetOf<String>()

    val checkouts = mutableMapOf<Path, Checkout>()

    var greeted = false
}

internal class Sessions(
    idleLimitMillis: Long,
    private val ticker: Ticker
) {
    private val sessions = Caffeine.newBuilder().expireAfterAccess(
        Duration.ofMillis(idleLimitMillis)
    ).ticker(ticker).executor(Runnable::run).build<String, Session>()

    val size: Int
        get() {
            sessions.cleanUp()
            return sessions.estimatedSize().toInt()
        }

    fun get(id: String, harness: String): Session =
        sessions.get(id) { Session(id, harness) }.also { it.lastEvent = ticker.read() }

    fun active(millis: Long): Int {
        val since = ticker.read() - millis * 1_000_000
        return sessions.asMap().values.count { it.lastEvent >= since }
    }
}

internal fun signature(finding: Finding, lines: List<String>): String =
    "${finding.analyzer}|${finding.rule}|${finding.message}|${lines.getOrNull(finding.line - 1)?.trim().orEmpty()}"

internal fun keys(findings: List<Finding>, lines: List<String>): List<String> {
    val seen = mutableMapOf<String, Int>()
    return findings.map { finding ->
        val base = signature(finding, lines)
        "$base#${seen.merge(base, 1, Int::plus)}"
    }
}

internal fun introduced(current: List<Finding>, currentText: String, baseline: List<Finding>, baselineText: String?): List<Finding> {
    val accounted = mutableMapOf<String, Int>()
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
