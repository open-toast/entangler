package com.toasttab.entangler.session

import com.toasttab.entangler.Metrics
import com.toasttab.entangler.Mode
import com.toasttab.entangler.Settings
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.RepoChecks
import com.toasttab.entangler.engine.SPECULATIVE
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.engine.URGENT
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.harness.Replies
import com.toasttab.entangler.workspace.TreeState
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readTreeState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.withLock
import kotlin.io.path.readText

internal class Guidance(
    private val worktrees: Worktrees,
    private val scheduler: Scheduler,
    private val repoChecks: RepoChecks,
    private val sessions: Sessions,
    private val log: EventLog,
    private val settings: Settings,
    private val metrics: Metrics,
) {
    private class Record {
        val analyses = mutableListOf<JsonObject>()
        var pending = 0
        var withheld = 0
        var unresolved = -1
        var resolved = -1
    }

    private val lastAnalyzed = ConcurrentHashMap<Path, String>()

    @Volatile
    var lastEventMillis: Long = System.currentTimeMillis()
        private set

    fun handle(event: HookEvent): String {
        lastEventMillis = System.currentTimeMillis()
        val mode = settings.mode()
        if (mode == Mode.OFF) {
            return Replies.NONE
        }
        val session = sessions.get(event.session, event.harness)
        session.turn.withLock {
            val started = System.nanoTime()
            val record = Record()
            val fresh = mutableListOf<Pair<FileState, Finding>>()
            var blocked: String? = null
            startSession(session, event)
            when (event.name) {
                "PreToolUse" -> before(session, event)
                "PostToolUse" -> fresh += after(session, event, record)
                "UserPromptSubmit" -> fresh += gather(session, 0, record)
                "Stop" -> blocked = stop(session, event, record)
            }
            val told = mode == Mode.ON && (fresh.isNotEmpty() || blocked != null)
            log.append(entry(event, mode, started, record, fresh, blocked != null))
            if (told) {
                fresh.groupingBy { it.second.analyzer }.eachCount().forEach { (analyzer, count) -> metrics.record("findings told|$analyzer", count.toLong()) }
            }
            return when {
                !told -> Replies.NONE
                blocked != null -> Replies.block(blocked)
                else -> Replies.context(event.name, render(EDIT_HEADER, fresh))
            }
        }
    }

    private fun before(session: Session, event: HookEvent) {
        for (file in event.editedFiles()) {
            val state = state(session, file) ?: continue
            val disk = read(file)
            establishBaseline(state, disk)
            event.proposedContent(disk)?.let { submit(state, it) }
        }
    }

    private fun after(session: Session, event: HookEvent, record: Record): List<Pair<FileState, Finding>> {
        event.readFile()?.let { file ->
            val located = worktrees.find(file)
            val content = read(file)
            if (located != null && content != null && file !in session.files) {
                scheduler.submit(Target(located.first, located.second, content), SPECULATIVE)
            }
        }
        var edited = false
        for (file in event.editedFiles()) {
            val state = state(session, file) ?: continue
            val disk = read(file) ?: continue
            if (!state.baselineKnown) {
                establishBaseline(state, headContent(state))
            }
            state.edited = true
            submit(state, disk)
            edited = true
        }
        return gather(session, if (edited) settings.editWaitMillis else 0, record)
    }

    private fun stop(session: Session, event: HookEvent, record: Record): String? {
        val worktree = event.cwd?.let(worktrees::at)
        val tree = worktree?.let { discover(session, it) }
        val edited = session.files.values.filter { it.edited }
        for (state in edited) {
            val disk = read(state.worktree.root.resolve(state.relPath))
            if (disk == null) {
                state.current = null
            } else {
                submit(state, disk)
            }
        }
        val deadline = System.nanoTime() + settings.stopWaitMillis * 1_000_000
        val repo = if (edited.isNotEmpty() && worktree != null) repoIntroduced(session, worktree, tree, deadline, record) else emptyList()
        gather(session, settings.stopWaitMillis, record)
        val byState = edited.associateWith(::unresolved)
        val unresolved = byState.flatMap { (state, findings) -> findings.map { state to it } }
        record.unresolved = unresolved.size + repo.size
        record.resolved =
            byState.entries.sumOf { (state, findings) ->
                val present = findings.groupBy { it.analyzer }.values.flatMap { keys(it, state.current?.content?.lines().orEmpty()) }.toSet()
                state.delivered.keys.count { it !in present }
            }
        if (event.stopHookActive || (unresolved.isEmpty() && repo.isEmpty())) {
            return null
        }
        return buildString {
            if (unresolved.isNotEmpty()) {
                append(render(STOP_HEADER, unresolved))
            }
            if (repo.isNotEmpty()) {
                append("Repository checks now fail:\n")
                repo.take(MAX_FINDINGS).forEach { append("  ${it.rule}: ${it.message.take(MAX_MESSAGE)}\n") }
            }
        }
    }

    private fun gather(session: Session, waitMillis: Long, record: Record): List<Pair<FileState, Finding>> {
        val deadline = System.nanoTime() + waitMillis * 1_000_000
        val fresh = mutableListOf<Pair<FileState, Finding>>()
        for (state in session.files.values) {
            val current = state.current ?: continue
            if (!state.edited) {
                continue
            }
            val lines = current.content.lines()
            for ((analyzer, future) in current.analyses) {
                val key = "${current.hash}|$analyzer"
                if (key in state.folded) {
                    continue
                }
                val analysis = await(future, deadline)
                val baselineFuture = state.baseline?.analyses?.get(analyzer)
                val baseline = baselineFuture?.let { await(it, deadline) }
                if (analysis == null || (baselineFuture != null && baseline == null)) {
                    record.pending++
                    continue
                }
                val new = introduced(analysis.findings, current.content, baseline?.findings.orEmpty(), state.baseline?.content)
                val trusted = if (new.isEmpty()) analysis.outcome != Outcome.DEGRADED else trusted(state, current, analyzer, analysis, deadline)
                if (trusted == null) {
                    record.pending++
                    continue
                }
                state.folded += key
                record.analyses += describe(state, analyzer, analysis)
                if (!trusted) {
                    record.withheld += analysis.findings.size
                    continue
                }
                new.zip(keys(new, lines)).forEach { (finding, key) ->
                    if (state.delivered.putIfAbsent(key, finding) == null) {
                        fresh += state to finding
                    }
                }
            }
        }
        return fresh
    }

    private fun unresolved(state: FileState): List<Finding> {
        val current = state.current ?: return emptyList()
        return current.analyses.flatMap { (analyzer, future) ->
            val analysis = future.getNow(null) ?: return@flatMap emptyList()
            val new = introduced(analysis.findings, current.content, state.baseline?.analyses?.get(analyzer)?.getNow(null)?.findings.orEmpty(), state.baseline?.content)
            if (new.isNotEmpty() && trusted(state, current, analyzer, analysis, 0) == true) new else emptyList()
        }
    }

    private fun trusted(state: FileState, snapshot: Snapshot, analyzer: String, analysis: Analysis, deadline: Long): Boolean? {
        if (analysis.outcome == Outcome.DEGRADED) {
            return false
        }
        if (analyzer != "lint") {
            return true
        }
        val typed = await(snapshot.analyses[TYPED] ?: return true, deadline) ?: return null
        if (typed.outcome != Outcome.OK || typed.compiles == true) {
            return typed.outcome == Outcome.OK
        }
        val check =
            snapshot.compileCheck
                ?: scheduler.submit(TYPED, Target(state.worktree, state.relPath, snapshot.content, compileCheck = true), URGENT)?.also { snapshot.compileCheck = it }
                ?: return false
        return await(check, deadline)?.let { it.outcome == Outcome.OK }
    }

    private fun repoIntroduced(session: Session, worktree: Worktree, tree: TreeState?, deadline: Long, record: Record): List<Finding> {
        val baseline = session.repoBaseline?.let { await(it, deadline) }
        val asked = System.nanoTime()
        val now = await(repoChecks.current(worktree, URGENT, tree), deadline)
        if (now == null) {
            record.pending++
            return emptyList()
        }
        metrics.record("repo checks at stop µs|${if (now.cached) "reused" else "ran"}", (System.nanoTime() - asked) / 1_000)
        record.analyses += describe(null, "repo-check", now)
        val known = baseline?.findings.orEmpty().map { "${it.rule}|${it.message}" }.toSet()
        return now.findings.filter { "${it.rule}|${it.message}" !in known }.onEach { session.repoDelivered += "${it.rule}|${it.message}" }
    }

    private fun startSession(session: Session, event: HookEvent) {
        if (session.repoBaseline != null) {
            return
        }
        val worktree = event.cwd?.let(worktrees::at) ?: return
        session.repoBaseline = repoChecks.current(worktree, SPECULATIVE, null)
        val relPath = lastAnalyzed[worktree.repo.main] ?: return
        val content = read(worktree.root.resolve(relPath)) ?: return
        scheduler.submit(Target(worktree, relPath, "$content\n// warm-up ${System.nanoTime()}\n"), SPECULATIVE)
    }

    private fun discover(session: Session, worktree: Worktree): TreeState? {
        val asked = System.nanoTime()
        val tree = readTreeState(worktree.root) ?: return null
        metrics.record("tree state at stop µs", (System.nanoTime() - asked) / 1_000)
        val states =
            tree.present.asSequence()
                .filter { path -> SOURCE_SUFFIXES.any(path::endsWith) }
                .take(MAX_DISCOVERED)
                .mapNotNull { state(session, worktree.root.resolve(it)) }
                .toList()
        states.filterNot { it.baselineKnown }.groupBy { it.worktree.root }.forEach { (root, unknown) ->
            val committed = readCommitted(root, unknown.map { it.relPath })
            unknown.forEach { establishBaseline(it, committed[it.relPath]) }
        }
        states.forEach { it.edited = true }
        return tree
    }

    private fun state(session: Session, file: Path): FileState? {
        session.files[file]?.let { return it }
        val (worktree, relPath) = worktrees.find(file) ?: return null
        return FileState(worktree, relPath).also { session.files[file] = it }
    }

    private fun establishBaseline(state: FileState, content: String?) {
        if (!state.baselineKnown) {
            state.baseline = content?.let { snapshot(state, it) }
            state.baselineKnown = true
        }
    }

    private fun submit(state: FileState, content: String) {
        if (state.current?.content != content) {
            state.current = snapshot(state, content)
        }
    }

    private fun snapshot(state: FileState, content: String): Snapshot {
        val target = Target(state.worktree, state.relPath, content)
        lastAnalyzed[state.worktree.repo.main] = state.relPath
        return Snapshot(content, target.hash, scheduler.submit(target, URGENT))
    }

    private fun headContent(state: FileState): String? =
        runCatching {
            val process = ProcessBuilder("git", "-C", state.worktree.root.toString(), "show", "HEAD:${state.relPath}").redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val output = process.inputStream.readAllBytes().toString(Charsets.UTF_8)
            output.takeIf { process.waitFor() == 0 }
        }.getOrNull()

    private fun read(file: Path): String? =
        runCatching { file.takeIf { Files.isRegularFile(it) && Files.size(it) <= MAX_FILE_BYTES }?.readText() }.getOrNull()

    private fun await(future: CompletableFuture<out Analysis?>, deadline: Long): Analysis? {
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) {
            return future.getNow(null)
        }
        return try {
            future.get(remaining, TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            null
        }
    }

    private fun render(header: String, findings: List<Pair<FileState, Finding>>): String =
        buildString {
            append(header).append('\n')
            findings.take(MAX_FINDINGS).groupBy({ it.first.relPath }, { it.second }).forEach { (path, list) ->
                append(path).append('\n')
                list.forEach { append("  ${it.line}:${it.column} ${it.analyzer} ${it.rule}: ${it.message.take(MAX_MESSAGE)}\n") }
            }
            if (findings.size > MAX_FINDINGS) {
                append("and ${findings.size - MAX_FINDINGS} more\n")
            }
        }

    private fun describe(state: FileState?, analyzer: String, analysis: Analysis): JsonObject =
        buildJsonObject {
            put("file", state?.relPath)
            put("analyzer", analyzer)
            put("outcome", analysis.outcome.name)
            put("micros", analysis.micros)
            put("cached", analysis.cached)
            put("findings", analysis.findings.size)
            put("note", analysis.note)
            analysis.compiles?.let { put("compiles", it) }
        }

    private fun entry(event: HookEvent, mode: Mode, started: Long, record: Record, fresh: List<Pair<FileState, Finding>>, blocked: Boolean): JsonObject =
        buildJsonObject {
            put("at", System.currentTimeMillis())
            put("session", event.session)
            put("harness", event.harness)
            put("event", event.name)
            put("tool", event.tool)
            put("mode", mode.name)
            put("micros", (System.nanoTime() - started) / 1_000)
            put("pending", record.pending)
            put("withheld", record.withheld)
            put("blocked", blocked)
            if (record.unresolved >= 0) {
                put("unresolved", record.unresolved)
                put("resolved", record.resolved)
            }
            put("analyses", buildJsonArray { record.analyses.forEach(::add) })
            put(
                "told",
                buildJsonArray {
                    fresh.forEach { (state, finding) ->
                        addJsonObject {
                            put("file", state.relPath)
                            put("analyzer", finding.analyzer)
                            put("rule", finding.rule)
                            put("line", finding.line)
                        }
                    }
                },
            )
        }
}

private const val TYPED = "detekt-tr"
private const val EDIT_HEADER = "This repository's static analysis reports problems this edit introduced. Fix them now."
private const val STOP_HEADER = "This repository's static analysis still reports problems your changes introduced. Fix them before finishing."
private const val MAX_FINDINGS = 15
private const val MAX_MESSAGE = 300
private const val MAX_DISCOVERED = 40
private const val MAX_FILE_BYTES = 1_000_000L
private val SOURCE_SUFFIXES = listOf(".kt", ".kts", ".java")
