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
import com.toasttab.entangler.engine.UNFORMATTED
import com.toasttab.entangler.engine.URGENT
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.harness.Replies
import com.toasttab.entangler.workspace.SPOTLESS
import com.toasttab.entangler.workspace.TaskTable
import com.toasttab.entangler.workspace.TreeState
import com.toasttab.entangler.workspace.Wirings
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import com.toasttab.entangler.workspace.operationUnderWay
import com.toasttab.entangler.workspace.readBranchChanges
import com.toasttab.entangler.workspace.readCommitsSince
import com.toasttab.entangler.workspace.readCommitted
import com.toasttab.entangler.workspace.readHead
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.withLock
import kotlin.io.path.readText

internal class Guidance(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val scheduler: Scheduler,
    private val repoChecks: RepoChecks,
    private val sessions: Sessions,
    private val log: EventLog,
    private val settings: Settings,
    private val metrics: Metrics,
    private val launcher: Path,
) {
    private class Record {
        val analyses = mutableListOf<JsonObject>()
        val late = sortedSetOf<String>()
        var pending = 0
        var withheld = 0
        var unresolved = -1
        var resolved = -1
        var tasks: JsonObject? = null
    }

    private class Asked(
        val name: String,
        val analyzers: Set<String>
    )

    private class Review(
        val why: String,
        val files: List<String>,
        val findings: List<Pair<String, Finding>>?,
        val answered: List<Asked>
    )

    private class Advice(
        val note: String,
        val told: List<Pair<String, Finding>>
    )

    private val background = Executors.newVirtualThreadPerTaskExecutor()

    private val lastAnalyzed = ConcurrentHashMap<Path, String>()

    @Volatile
    var lastEventMillis: Long = System.currentTimeMillis()
        private set

    fun handle(event: HookEvent): String {
        lastEventMillis = System.currentTimeMillis()
        if (settings.mode() == Mode.OFF) {
            return Replies.NONE
        }
        val session = sessions.get(event.session, event.harness)
        session.turn.withLock {
            val started = System.nanoTime()
            val record = Record()
            val fresh = mutableListOf<Pair<FileState, Finding>>()
            var blocked: String? = null
            var advice: String? = null
            val concerned = enter(session, event)
            recheck(session)
            when (event.name) {
                "SessionStart" -> advice = greet(session, concerned)

                "PreToolUse" -> {
                    before(session, event)
                    if (event.command != null) {
                        val deadline = System.nanoTime() + settings.editWaitMillis * 1_000_000
                        fold(session, deadline)
                        val found = gather(session, ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0), record)
                        val advised = advise(session, event, concerned, record)
                        advice = advised?.note
                        fresh += found.filterNot { (state, finding) -> (state.relPath to finding) in advised?.told.orEmpty() }
                    }
                }

                "PostToolUse" -> {
                    fold(session, 0)
                    fresh += after(session, event, record)
                    if (event.command != null) {
                        concerned.forEach { look(session, it) }
                    }
                }

                "UserPromptSubmit" -> {
                    if (!session.greeted) {
                        advice = greet(session, concerned)
                    }
                    fold(session, 0)
                    fresh += gather(session, 0, record)
                }

                "Stop" -> blocked = stop(session, event, record)
            }
            if (event.name == "PostToolUse" && event.editsFiles && (record.analyses.isNotEmpty() || record.pending > 0)) {
                metrics.record(if (record.late.isEmpty()) "edit replies|complete" else "edit replies|late|${record.late.joinToString("+")}", 1)
            }
            val told = fresh.isNotEmpty() || blocked != null || advice != null
            log.append(entry(event, started, record, fresh, blocked != null))
            if (told) {
                fresh.groupingBy {
                    it.second.analyzer
                }.eachCount().forEach { (analyzer, count) -> metrics.record("findings told|$analyzer", count.toLong()) }
            }
            return when {
                !told -> Replies.NONE

                blocked != null -> Replies.block(blocked)

                else -> Replies.context(
                    event.name,
                    listOfNotNull(
                        advice,
                        render(EDIT_HEADER, fresh).takeIf {
                            fresh.isNotEmpty()
                        }
                    ).joinToString("\n")
                )
            }
        }
    }

    private fun greet(session: Session, concerned: List<Checkout>): String? =
        concerned.firstOrNull()?.let { standing(it.worktree) }?.also { session.greeted = true }

    private fun recheck(session: Session) {
        for (state in session.files.values) {
            val wiring = wirings.of(state.worktree)
            state.baseline?.takeIf { it.wiring !== wiring }?.let { state.baseline = snapshot(state, it.content) }
            state.current?.takeIf { it.wiring !== wiring }?.let { state.current = snapshot(state, it.content) }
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
            wirings.need(state.worktree, state.relPath)
            submit(state, disk)
            edited = true
        }
        return gather(session, if (edited) settings.editWaitMillis else 0, record)
    }

    private fun stop(session: Session, event: HookEvent, record: Record): String? {
        val asked = System.nanoTime()
        val looks = session.checkouts.values.map { checkout ->
            checkout to
                CompletableFuture.supplyAsync({ survey(checkout.worktree, checkout.commit) }, background)
        }
        val trees =
            looks.associate { (checkout, look) ->
                checkout.survey = null
                adopt(session, checkout, look.join())
                checkout to look.join().tree
            }
        metrics.record("tree state at stop µs", (System.nanoTime() - asked) / 1_000)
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
        val changed = edited.mapTo(mutableSetOf()) { it.worktree.root }
        val repo =
            session.checkouts.values.filter { it.worktree.root in changed && !operationUnderWay(it.worktree.root) }
                .flatMap { repoIntroduced(session, it, trees[it], deadline, record) }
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
                val trusted = trusted(current, analyzer, deadline)
                if (analysis == null || (baselineFuture != null && baseline == null) || trusted == null) {
                    record.pending++
                    record.late += analyzer
                    continue
                }
                state.folded += key
                record.analyses += describe(state, analyzer, analysis)
                if (analysis.outcome == Outcome.DEGRADED || !trusted) {
                    record.withheld += analysis.findings.size
                    continue
                }
                val new = introduced(analysis.findings, current.content, baseline?.findings.orEmpty(), state.baseline?.content)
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
            val analysis = future.getNow(null)
            val trusted = trusted(current, analyzer, 0)
            if (analysis == null || analysis.outcome == Outcome.DEGRADED || trusted != true) {
                emptyList()
            } else {
                introduced(
                    analysis.findings,
                    current.content,
                    state.baseline?.analyses?.get(analyzer)?.getNow(null)?.findings.orEmpty(),
                    state.baseline?.content
                )
            }
        }
    }

    private fun trusted(snapshot: Snapshot, analyzer: String, deadline: Long): Boolean? {
        val read = snapshot.analyses[SPOTLESS]?.let { await(it, deadline) ?: return null }
        if (read?.outcome == Outcome.FAILED) {
            return false
        }
        if (analyzer != "lint") {
            return true
        }
        val gate = snapshot.analyses["detekt-tr"] ?: return true
        return await(gate, deadline)?.let { it.outcome == Outcome.OK }
    }

    private fun repoIntroduced(session: Session, checkout: Checkout, tree: TreeState?, deadline: Long, record: Record): List<Finding> {
        val baseline = checkout.repoBaseline?.let { await(it, deadline) }
        val asked = System.nanoTime()
        val now = await(repoChecks.current(checkout.worktree, URGENT, tree), deadline)
        if (now == null) {
            record.pending++
            return emptyList()
        }
        metrics.record("repo checks at stop µs|${if (now.cached) "reused" else "ran"}", (System.nanoTime() - asked) / 1_000)
        record.analyses += describe(null, "repo-check", now)
        val known = baseline?.findings.orEmpty().map { "${it.rule}|${it.message}" }.toSet()
        return now.findings.filter { "${it.rule}|${it.message}" !in known }.onEach { session.repoDelivered += "${it.rule}|${it.message}" }
    }

    private fun enter(session: Session, event: HookEvent): List<Checkout> {
        val concerned = event.command?.let { worktrees.concerned(it, event.cwd) } ?: listOfNotNull(event.cwd?.let(worktrees::at))
        return concerned.map { checkout(session, it) }
    }

    private fun checkout(session: Session, worktree: Worktree): Checkout =
        session.checkouts.getOrPut(worktree.root) {
            Checkout(worktree).also {
                it.commit = readHead(worktree.root)
                it.repoBaseline = repoChecks.current(worktree, SPECULATIVE, null)
                warm(worktree)
            }
        }

    private fun warm(worktree: Worktree) {
        val relPath = lastAnalyzed[worktree.repo.main] ?: return
        val content = read(worktree.root.resolve(relPath)) ?: return
        scheduler.submit(Target(worktree, relPath, "$content\n// warm-up ${System.nanoTime()}\n"), SPECULATIVE)
    }

    private fun look(session: Session, checkout: Checkout) {
        val since = checkout.commit
        val asked = System.nanoTime()
        val look =
            CompletableFuture.supplyAsync(
                {
                    survey(checkout.worktree, since).also {
                        metrics.record(
                            "tree state after a shell command µs",
                            (System.nanoTime() - asked) / 1_000
                        )
                    }
                },
                background,
            )
        checkout.survey = look
        look.thenRunAsync({ session.turn.withLock { fold(session, checkout, look) } }, background)
    }

    private fun fold(session: Session, deadline: Long) {
        for (checkout in session.checkouts.values) {
            val look = checkout.survey ?: continue
            val remaining = deadline - System.nanoTime()
            val finished =
                look.isDone ||
                    (remaining > 0 && runCatching { look.get(remaining, TimeUnit.NANOSECONDS) }.isSuccess)
            if (finished) {
                fold(session, checkout, look)
            }
        }
    }

    private fun fold(session: Session, checkout: Checkout, look: CompletableFuture<Survey>) {
        if (checkout.survey === look) {
            checkout.survey = null
            adopt(session, checkout, look.join())
        }
    }

    private fun survey(worktree: Worktree, since: String?): Survey =
        runCatching {
            val root = worktree.root
            if (operationUnderWay(root)) {
                return Survey(null, emptyMap())
            }
            val tree = readTreeState(root) ?: return Survey(null, emptyMap())
            val changed = linkedMapOf<String, String?>()
            if (since != null && tree.commit != null && tree.commit != since) {
                for (commit in readCommitsSince(root, since)) {
                    val sources = commit.files.filter { source(it) && it !in changed }.take(MAX_DISCOVERED - changed.size)
                    val before = readCommitted(root, "${commit.id}^", sources)
                    sources.forEach { changed[it] = before[it] }
                }
            }
            val uncommitted = tree.present.filter { source(it) && it !in changed }.take(MAX_DISCOVERED - changed.size)
            val committed = readCommitted(root, "HEAD", uncommitted)
            uncommitted.forEach { changed[it] = committed[it] }
            Survey(tree, changed)
        }.getOrElse { Survey(null, emptyMap()) }

    private fun adopt(session: Session, checkout: Checkout, survey: Survey) {
        val tree = survey.tree ?: return
        checkout.commit = tree.commit ?: checkout.commit
        for ((relPath, before) in survey.changed) {
            val file = checkout.worktree.root.resolve(relPath)
            val state = state(session, file) ?: continue
            establishBaseline(state, before)
            state.edited = true
            wirings.need(state.worktree, state.relPath)
            val disk = read(file)
            if (disk == null) {
                state.current = null
            } else {
                submit(state, disk)
            }
        }
    }

    private fun advise(session: Session, event: HookEvent, concerned: List<Checkout>, record: Record): Advice? {
        val asked = gradleTasks(event.command.orEmpty()).ifEmpty { return null }
        val worktree = concerned.singleOrNull()?.worktree ?: return null
        val table = wirings.of(worktree).tasks
        val covered = asked.distinct().mapNotNull { name -> table.covered[name]?.let { Asked(name, it) } }
        if (covered.isEmpty()) {
            return null
        }
        val names = covered.map { it.name }
        val review = review(worktree, table, covered)
        val findings = review.findings
        val about = review.answered.map { it.name }
        val verdict =
            when {
                findings == null -> "not checked, ${review.why}"
                findings.isEmpty() -> "nothing found"
                else -> "problems found"
            }
        record.tasks =
            buildJsonObject {
                put("asked", names.joinToString(" "))
                put("verdict", verdict)
                put("about", about.joinToString(" "))
                put("files", review.files.size)
                put("findings", findings?.size ?: 0)
            }
        metrics.record("gradle tasks|${verdict.substringBefore(',')}", 1)
        if (findings == null) {
            return null
        }
        if (findings.isEmpty()) {
            return Advice(notNeeded(about, review.files), emptyList())
        }
        val untold = findings.filter { (path, finding) -> session.reviewed.add("$path|$finding") }
        return if (untold.isEmpty()) null else Advice(found(worktree, about, untold), untold)
    }

    private fun review(worktree: Worktree, table: TaskTable, covered: List<Asked>): Review {
        val root = worktree.root
        if (operationUnderWay(root)) {
            return Review("a merge or rebase is unfinished", emptyList(), null, emptyList())
        }
        val tree = readTreeState(root) ?: return Review("git could not report on the checkout", emptyList(), null, emptyList())
        val changes = readBranchChanges(root, tree) ?: return Review("the branch has no base to compare with", emptyList(), null, emptyList())
        val sources = changes.files.filter { source(it) && worktrees.find(root.resolve(it)) != null }
        val unable =
            covered.associateWith { task ->
                val alsoRead = table.alsoReads(task.analyzers, changes.files)
                when {
                    alsoRead != null -> "the branch changes $alsoRead"

                    sources.size > (
                        if (task.analyzers.any(
                                COMPILING::contains
                            )
                        ) {
                            MAX_REVIEWED_COMPILING
                        } else {
                            MAX_REVIEWED
                        }
                        ) -> "the branch changes ${sources.size} source files"

                    else -> null
                }
            }
        val able = covered.filter { unable[it] == null }
        if (able.isEmpty()) {
            return Review(unable.values.firstNotNullOf { it }, sources, null, emptyList())
        }
        val asked = able.flatMap { it.analyzers }.distinct()
        val started = asked + SPOTLESS + listOfNotNull("detekt-tr".takeIf { "lint" in asked })
        val before = readCommitted(root, changes.base, sources)
        val runs =
            sources.mapNotNull { relPath ->
                read(root.resolve(relPath))?.let { content ->
                    val now = Target(worktree, relPath, content)
                    val then = before[relPath]?.let { scheduler.submit(Target(worktree, relPath, it), URGENT, started) }
                    Triple(relPath, Snapshot(content, now.hash, wirings.of(worktree), scheduler.submit(now, URGENT, started)), then)
                }
            }
        val deadline = System.nanoTime() + settings.taskWaitMillis * 1_000_000
        val failed = mutableMapOf<String, String>()
        val findings = mutableListOf<Pair<String, Finding>>()
        for ((relPath, now, then) in runs) {
            for (analyzer in asked.filterNot(failed::containsKey)) {
                val analysis = await(now.analyses[analyzer] ?: continue, deadline)
                val baseline = then?.get(analyzer)?.let { await(it, deadline) }
                when {
                    analysis == null || (then?.get(analyzer) != null && baseline == null) -> failed[analyzer] =
                        "$analyzer did not finish in time"

                    analysis.outcome != Outcome.OK || trusted(now, analyzer, deadline) != true -> failed[analyzer] =
                        "$analyzer could not check $relPath"

                    else -> {
                        val known = baseline?.takeIf { it.outcome == Outcome.OK }?.findings.orEmpty()
                        findings += introduced(analysis.findings, now.content, known, before[relPath]).map { relPath to it }
                    }
                }
            }
        }
        val answered = able.filter { it.analyzers.none(failed::containsKey) }
        if (answered.isEmpty()) {
            return Review(failed.values.first(), sources, null, emptyList())
        }
        val answering = answered.flatMap { it.analyzers }
        return Review("", sources, findings.filter { it.second.analyzer in answering }, answered)
    }

    private fun found(worktree: Worktree, tasks: List<String>, findings: List<Pair<String, Finding>>): String =
        buildString {
            append("entangler: the analyzers behind ${tasks.joinToString(", ")} report these problems in the source files this branch changes. ")
            append("The tasks in that command may cover only some of these files:\n")
            findings.take(MAX_FINDINGS).groupBy({ it.first }, { it.second }).forEach { (path, list) ->
                append(path).append('\n')
                list.forEach { append("  ${it.line}:${it.column} ${it.analyzer} ${it.rule}: ${it.message.take(MAX_MESSAGE)}\n") }
            }
            if (findings.size > MAX_FINDINGS) {
                append("and ${findings.size - MAX_FINDINGS} more\n")
            }
            val unformatted = findings.filter { it.second.rule == UNFORMATTED }.map { it.first }.distinct()
            if (unformatted.isNotEmpty()) {
                append("To format: $launcher format ${unformatted.joinToString(" ") { worktree.root.resolve(it).toString() }}\n")
            }
        }

    private fun notNeeded(tasks: List<String>, files: List<String>): String {
        val changed = if (files.size == 1) "1 source file" else "${files.size} source files"
        val repeats = if (tasks.size == 1) "repeats" else "repeat"
        val them = if (tasks.size == 1) "it" else "them"
        return "entangler: ${tasks.joinToString(", ")} in that command $repeats analyzers that had already checked the $changed this branch " +
            "changes and found no problems. Leave $them out of later commands. To see for yourself what the analyzers find in a file, in " +
            "seconds: $launcher check <file>...\n"
    }

    private fun standing(worktree: Worktree): String? {
        val tasks = wirings.of(worktree).tasks.common()
        if (tasks.isEmpty()) {
            return null
        }
        return "entangler: this repository's static analysis runs here as you work. The analyzers behind the Gradle tasks " +
            "${tasks.joinToString(", ")} check each source file you change, by an edit or through the shell. Their findings on your " +
            "changes reach you with a later tool call, and anything left is reported before you finish. Do not run those tasks through " +
            "Gradle to validate your changes: they repeat the same analyzers and take minutes. The same goes for an umbrella task that " +
            "includes them, such as check or build: run the tasks you do need, such as the tests, by name. To verify files yourself, run " +
            "$launcher check <file>... which prints what each analyzer finds, in seconds. To format a file as the repository's formatter " +
            "would: $launcher format <file>\n"
    }

    private fun state(session: Session, file: Path): FileState? {
        session.files[file]?.let { return it }
        val (worktree, relPath) = worktrees.find(file) ?: return null
        checkout(session, worktree)
        return FileState(worktree, relPath).also { session.files[file] = it }
    }

    private fun source(relPath: String): Boolean =
        SOURCE_SUFFIXES.any(relPath::endsWith)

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
        val wiring = wirings.of(state.worktree)
        return Snapshot(content, target.hash, wiring, scheduler.submit(target, URGENT))
    }

    private fun headContent(state: FileState): String? =
        runCatching {
            val process = ProcessBuilder(
                "git",
                "-C",
                state.worktree.root.toString(),
                "show",
                "HEAD:${state.relPath}"
            ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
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
            val unformatted = findings.filter {
                it.second.rule == UNFORMATTED
            }.map { it.first.worktree.root.resolve(it.first.relPath) }.distinct()
            if (unformatted.isNotEmpty()) {
                append("To format: $launcher format ${unformatted.joinToString(" ")}\n")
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
        }

    private fun entry(event: HookEvent, started: Long, record: Record, fresh: List<Pair<FileState, Finding>>, blocked: Boolean): JsonObject =
        buildJsonObject {
            put("at", System.currentTimeMillis())
            put("session", event.session)
            put("harness", event.harness)
            put("event", event.name)
            put("tool", event.tool)
            put("micros", (System.nanoTime() - started) / 1_000)
            put("pending", record.pending)
            put("withheld", record.withheld)
            put("blocked", blocked)
            if (record.unresolved >= 0) {
                put("unresolved", record.unresolved)
                put("resolved", record.resolved)
            }
            record.tasks?.let { put("tasks", it) }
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

private const val EDIT_HEADER = "This repository's static analysis reports problems this edit introduced. Fix them now."
private const val STOP_HEADER = "This repository's static analysis still reports problems your changes introduced. Fix them before finishing."
private const val MAX_FINDINGS = 15
private const val MAX_MESSAGE = 300
private const val MAX_DISCOVERED = 40
private const val MAX_REVIEWED = 400
private const val MAX_REVIEWED_COMPILING = 40
private val COMPILING = setOf("detekt-tr", "lint")
private const val MAX_FILE_BYTES = 1_000_000L
private val SOURCE_SUFFIXES = listOf(".kt", ".kts", ".java", ".proto", ".toml")
