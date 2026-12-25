package com.toasttab.entangler.session

import com.toasttab.entangler.Journal
import com.toasttab.entangler.Mode
import com.toasttab.entangler.Settings
import com.toasttab.entangler.Stats
import com.toasttab.entangler.engine.Analysis
import com.toasttab.entangler.engine.Finding
import com.toasttab.entangler.engine.Scheduler
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.engine.UNFORMATTED
import com.toasttab.entangler.harness.HookEvent
import com.toasttab.entangler.harness.Replies
import com.toasttab.entangler.monotonic
import com.toasttab.entangler.toMicros
import com.toasttab.entangler.workspace.SPOTLESS
import com.toasttab.entangler.workspace.TaskTable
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
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.concurrent.withLock
import kotlin.io.path.readText

internal class Guidance(
    private val worktrees: Worktrees,
    private val wirings: Wirings,
    private val scheduler: Scheduler,
    private val sessions: Sessions,
    private val log: Journal,
    private val settings: Settings,
    private val stats: Stats,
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
        val older: Int,
        val answered: List<Asked>
    )

    private class Advice(
        val note: String,
        val told: List<Pair<String, Finding>>
    )

    private class Told(
        val relPath: String,
        val file: Path,
        val finding: Finding
    )

    private val command = word(launcher.toString())
    private val background = Executors.newVirtualThreadPerTaskExecutor()

    @Volatile
    var lastEvent: Instant = Instant.now()
        private set

    fun handle(event: HookEvent): String {
        lastEvent = Instant.now()
        if (settings.mode() == Mode.OFF) {
            return Replies.NONE
        }
        val session = sessions.get(event.session)
        val arrived = monotonic()
        session.turn.withLock {
            val started = monotonic()
            val heard = started - arrived < HEARD_WITHIN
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
                    if (event.command != null && heard) {
                        val deadline = monotonic() + settings.editWait
                        fold(session, deadline)
                        val found = gather(session, deadline, record)
                        val advised = advise(session, event, record)
                        advice = advised?.note
                        fresh += found.filterNot { (state, finding) -> (state.relPath to finding) in advised?.told.orEmpty() }
                    }
                }

                "PostToolUse" -> {
                    fold(session, monotonic())
                    val edited = after(session, event)
                    if (heard) {
                        fresh += gather(session, monotonic() + (if (edited) settings.editWait else Duration.ZERO), record)
                    }
                    if (edited && (record.analyses.isNotEmpty() || record.pending > 0)) {
                        stats.record(
                            if (record.late.isEmpty()) "edit replies|complete" else "edit replies|late|${record.late.joinToString("+")}",
                            1
                        )
                    }
                    if (event.command != null) {
                        concerned.forEach { look(session, it) }
                    }
                }

                "UserPromptSubmit" -> if (heard) {
                    if (!session.greeted) {
                        advice = greet(session, concerned)
                    }
                    fold(session, monotonic())
                    fresh += gather(session, monotonic(), record)
                }

                "Stop" -> if (heard && !event.stopHookActive) {
                    blocked = stop(session, record, fresh)
                }
            }
            val told = fresh.isNotEmpty() || blocked != null || advice != null
            log.append(entry(event, started, record, fresh, blocked != null))
            fresh.groupingBy {
                it.second.analyzer
            }.eachCount().forEach { (analyzer, count) -> stats.record("findings told|$analyzer", count.toLong()) }
            return when {
                !told -> Replies.NONE

                blocked != null -> Replies.block(blocked)

                else -> Replies.context(
                    event.name,
                    listOfNotNull(
                        advice,
                        render(EDIT_HEADER, fresh.map(::told)).takeIf {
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
            event.proposedContent(disk)?.let { scheduler.submit(Target(state.worktree, state.relPath, it)) }
        }
    }

    private fun after(session: Session, event: HookEvent): Boolean {
        event.readFile()?.let { file ->
            val located = worktrees.find(file)
            val content = read(file)
            if (located != null && content != null && file !in session.files) {
                scheduler.submit(Target(located.first, located.second, content))
            }
        }
        var edited = false
        for (file in event.editedFiles()) {
            val state = state(session, file) ?: continue
            val disk = read(file) ?: continue
            if (!state.baselineKnown) {
                establishBaseline(state, readCommitted(state.worktree.root, "HEAD", listOf(state.relPath))[state.relPath])
            }
            state.edited = true
            wirings.need(state.worktree, state.relPath)
            submit(state, disk)
            edited = true
        }
        return edited
    }

    private fun stop(session: Session, record: Record, fresh: MutableList<Pair<FileState, Finding>>): String? {
        val asked = monotonic()
        val looks = session.checkouts.values.map { it to survey(it) }
        looks.forEach { (checkout, look) ->
            checkout.survey = null
            adopt(session, checkout, look.join())
        }
        stats.record("tree state at stop µs", monotonic() - asked)
        val edited = session.files.values.filter { it.edited }
        edited.forEach(::refresh)
        fresh += gather(session, monotonic() + settings.stopWait, record)
        val byState = edited.associateWith(::unresolved)
        val unresolved = byState.flatMap { (state, findings) -> findings.map { state to it } }
        record.unresolved = unresolved.size
        record.resolved = byState.entries.sumOf { (state, findings) -> resolved(state, findings) }
        return if (unresolved.isEmpty()) null else render(STOP_HEADER, unresolved.map(::told))
    }

    private fun gather(session: Session, deadline: Duration, record: Record): List<Pair<FileState, Finding>> {
        val fresh = mutableListOf<Pair<FileState, Finding>>()
        for (state in session.files.values.filter { it.edited }) {
            val current = state.current ?: continue
            val lines = current.content.lines()
            for (analyzer in current.analyses.keys - current.folded) {
                val reading = current.introduced(analyzer, state.baseline, deadline)
                if (reading == Reading.Pending) {
                    record.pending++
                    record.late += analyzer
                    continue
                }
                current.folded += analyzer
                record.analyses += describe(state, analyzer, current.analyses.getValue(analyzer).join())
                when (reading) {
                    is Reading.Findings -> reading.list.zip(keys(reading.list, lines)).forEach { (finding, key) ->
                        if (state.delivered.add(key)) {
                            fresh += state to finding
                        }
                    }

                    is Reading.Unreliable -> record.withheld += reading.withheld

                    Reading.Pending -> Unit
                }
            }
        }
        return fresh
    }

    private fun unresolved(state: FileState): List<Finding> {
        val current = state.current ?: return emptyList()
        val now = monotonic()
        return current.analyses.keys.flatMap { (current.introduced(it, state.baseline, now) as? Reading.Findings)?.list.orEmpty() }
    }

    private fun resolved(state: FileState, present: List<Finding>): Int {
        val current = state.current
        val now = monotonic()
        val saying = current?.analyses?.keys.orEmpty().filter { current?.reading(it, now) is Reading.Findings }
        val there = keys(present, current?.content?.lines().orEmpty()).toSet()
        val gone = state.delivered.filter { key -> key !in there && (current == null || saying.any { key.startsWith("$it|") }) }
        state.delivered -= gone.toSet()
        return gone.size
    }

    private fun enter(session: Session, event: HookEvent): List<Checkout> {
        val concerned = event.command?.let { worktrees.concerned(it, event.cwd) } ?: listOfNotNull(event.cwd?.let(worktrees::at))
        return concerned.map { checkout(session, it) }
    }

    private fun checkout(session: Session, worktree: Worktree): Checkout =
        session.checkouts.getOrPut(worktree.root) { Checkout(worktree).also { it.commit = readHead(worktree.root) } }

    private fun look(session: Session, checkout: Checkout) {
        val asked = monotonic()
        val look = survey(checkout)
        checkout.survey = look
        look.thenRunAsync(
            {
                stats.record("tree state after a shell command µs", monotonic() - asked)
                session.turn.withLock { fold(session, checkout, look) }
            },
            background,
        )
    }

    private fun fold(session: Session, deadline: Duration) {
        for (checkout in session.checkouts.values) {
            val look = checkout.survey ?: continue
            if (look.isDone || await(look, deadline) != null) {
                fold(session, checkout, look)
            }
        }
    }

    private fun fold(session: Session, checkout: Checkout, look: CompletableFuture<Survey?>) {
        if (checkout.survey === look) {
            checkout.survey = null
            adopt(session, checkout, look.join())
        }
    }

    private fun survey(checkout: Checkout): CompletableFuture<Survey?> {
        val since = checkout.commit
        val seen = checkout.seen.toMap()
        val entered = FileTime.from(checkout.entered - CLOCK_MARGIN)
        return CompletableFuture.supplyAsync({ survey(checkout.worktree.root, since, entered, seen) }, background)
    }

    private fun survey(root: Path, since: String?, entered: FileTime, seen: Map<String, FileTime>): Survey? =
        runCatching {
            if (operationUnderWay(root)) {
                return null
            }
            val tree = readTreeState(root) ?: return null
            val changed = linkedMapOf<String, String?>()
            if (since != null && tree.commit != null && tree.commit != since) {
                for (commit in readCommitsSince(root, since)) {
                    val sources = commit.files.filter { source(it) && it !in changed }.take(MAX_DISCOVERED - changed.size)
                    val before = readCommitted(root, "${commit.id}^", sources)
                    sources.forEach { changed[it] = before[it] }
                }
            }
            val modified =
                tree.present.asSequence().filter { source(it) && it !in changed }.mapNotNull { relPath ->
                    runCatching {
                        Files.getLastModifiedTime(root.resolve(relPath))
                    }.getOrNull()?.takeIf { it > (seen[relPath] ?: entered) }?.let {
                        relPath to
                            it
                    }
                }.take(MAX_DISCOVERED - changed.size).toMap()
            val committed = readCommitted(root, "HEAD", modified.keys.toList())
            modified.keys.forEach { changed[it] = committed[it] }
            Survey(tree.commit, changed, modified)
        }.getOrNull()

    private fun adopt(session: Session, checkout: Checkout, survey: Survey?) {
        survey ?: return
        checkout.commit = survey.commit ?: checkout.commit
        checkout.seen += survey.modified
        for ((relPath, before) in survey.changed) {
            val state = state(session, checkout.worktree.root.resolve(relPath)) ?: continue
            establishBaseline(state, before)
            state.edited = true
            wirings.need(state.worktree, state.relPath)
            refresh(state)
        }
    }

    private fun refresh(state: FileState) {
        val disk = read(state.worktree.root.resolve(state.relPath))
        if (disk == null) {
            state.current = null
        } else {
            submit(state, disk)
        }
    }

    private fun advise(session: Session, event: HookEvent, record: Record): Advice? {
        val command = event.command.orEmpty()
        val asked = gradleTasks(command).ifEmpty { return null }
        val worktree = event.cwd?.let { worktrees.ranIn(command, it) } ?: return null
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
                findings.isNotEmpty() -> "problems found"
                review.older > 0 -> "only problems the branch did not introduce"
                else -> "nothing found"
            }
        record.tasks =
            buildJsonObject {
                put("asked", names.joinToString(" "))
                put("verdict", verdict)
                put("about", about.joinToString(" "))
                put("files", review.files.size)
                put("findings", findings?.size ?: 0)
            }
        stats.record("gradle tasks|${verdict.substringBefore(',')}", 1)
        if (findings == null || (findings.isEmpty() && review.older > 0)) {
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
            return Review("a merge or rebase is unfinished", emptyList(), null, 0, emptyList())
        }
        val tree = readTreeState(root) ?: return Review("git could not report on the checkout", emptyList(), null, 0, emptyList())
        val changes = readBranchChanges(root, tree) ?: return Review("the branch has no base to compare with", emptyList(), null, 0, emptyList())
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
            return Review(unable.values.firstNotNullOf { it }, sources, null, 0, emptyList())
        }
        val asked = able.flatMap { it.analyzers }.distinct()
        val started = asked + SPOTLESS + listOfNotNull("detekt-tr".takeIf { "lint" in asked })
        val before = readCommitted(root, changes.base, sources)
        val wiring = wirings.of(worktree)
        val runs =
            sources.mapNotNull { relPath ->
                read(root.resolve(relPath))?.let { content ->
                    val then = before[relPath]?.let { Snapshot(it, wiring, scheduler.submit(Target(worktree, relPath, it), started)) }
                    Triple(relPath, Snapshot(content, wiring, scheduler.submit(Target(worktree, relPath, content), started)), then)
                }
            }
        val deadline = monotonic() + settings.taskWait
        val failed = mutableMapOf<String, String>()
        val findings = mutableListOf<Pair<String, Finding>>()
        val older = mutableMapOf<String, Int>()
        for ((relPath, now, then) in runs) {
            for (analyzer in asked.filter { it in now.analyses && it !in failed }) {
                when (val reading = now.introduced(analyzer, then, deadline)) {
                    Reading.Pending -> failed[analyzer] = "$analyzer did not finish in time"

                    is Reading.Unreliable -> failed[analyzer] = "$analyzer could not check $relPath"

                    is Reading.Findings -> {
                        findings += reading.list.map { relPath to it }
                        older.merge(analyzer, now.analyses.getValue(analyzer).join().findings.size - reading.list.size, Int::plus)
                    }
                }
            }
        }
        val answered = able.filter { it.analyzers.none(failed::containsKey) }
        if (answered.isEmpty()) {
            return Review(failed.values.first(), sources, null, 0, emptyList())
        }
        val answering = answered.flatMap { it.analyzers }
        return Review("", sources, findings.filter { it.second.analyzer in answering }, answering.sumOf { older[it] ?: 0 }, answered)
    }

    private fun found(worktree: Worktree, tasks: List<String>, findings: List<Pair<String, Finding>>): String =
        render(
            "entangler: the analyzers behind ${tasks.joinToString(", ")} report these problems in the source files this branch changes. " +
                "The tasks in that command may cover only some of these files:",
            findings.map { (path, finding) -> Told(path, worktree.root.resolve(path), finding) }
        )

    private fun notNeeded(tasks: List<String>, files: List<String>): String {
        val changed = if (files.size == 1) "1 source file" else "${files.size} source files"
        val repeats = if (tasks.size == 1) "repeats" else "repeat"
        val them = if (tasks.size == 1) "it" else "them"
        return "entangler: ${tasks.joinToString(", ")} in that command $repeats analyzers that had already checked the $changed this branch " +
            "changes and found no problems. Leave $them out of later commands. To see for yourself what the analyzers find in a file, in " +
            "seconds: $command check <file>...\n"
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
            "$command check <file>... which prints what each analyzer finds, in seconds. To format a file as the repository's formatter " +
            "would: $command format <file>\n"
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
            state.baseline = state.baseline?.let { if (it.whole()) it else snapshot(state, it.content) }
            state.current = snapshot(state, content)
        }
    }

    private fun snapshot(state: FileState, content: String): Snapshot =
        Snapshot(content, wirings.of(state.worktree), scheduler.submit(Target(state.worktree, state.relPath, content)))

    private fun read(file: Path): String? =
        runCatching { file.takeIf { Files.isRegularFile(it) && Files.size(it) <= MAX_FILE_BYTES }?.readText() }.getOrNull()

    private fun told(found: Pair<FileState, Finding>): Told =
        Told(found.first.relPath, found.first.worktree.root.resolve(found.first.relPath), found.second)

    private fun render(header: String, findings: List<Told>): String =
        buildString {
            append(header).append('\n')
            findings.take(MAX_FINDINGS).groupBy({ it.relPath }, { it.finding }).forEach { (path, list) ->
                append(path).append('\n')
                list.forEach { append("  ${it.line}:${it.column} ${it.analyzer} ${it.rule}: ${it.message.take(MAX_MESSAGE)}\n") }
            }
            if (findings.size > MAX_FINDINGS) {
                append("and ${findings.size - MAX_FINDINGS} more\n")
            }
            val unformatted = findings.filter { it.finding.rule == UNFORMATTED }.map { it.file }.distinct()
            if (unformatted.isNotEmpty()) {
                append("To format: $command format ${unformatted.joinToString(" ") { word(it.toString()) }}\n")
            }
        }

    private fun describe(state: FileState, analyzer: String, analysis: Analysis): JsonObject =
        buildJsonObject {
            put("file", state.relPath)
            put("analyzer", analyzer)
            put("outcome", analysis.outcome.name)
            put("micros", analysis.took.toMicros())
            put("cached", analysis.cached)
            put("findings", analysis.findings.size)
            put("note", analysis.note)
        }

    private fun entry(event: HookEvent, started: Duration, record: Record, fresh: List<Pair<FileState, Finding>>, blocked: Boolean): JsonObject =
        buildJsonObject {
            put("at", Instant.now().toEpochMilli())
            put("session", event.session)
            put("harness", event.harness)
            put("event", event.name)
            put("tool", event.tool)
            put("micros", (monotonic() - started).toMicros())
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

private const val EDIT_HEADER = "This repository's static analysis reports problems your changes introduced. Fix them now."
private const val STOP_HEADER = "This repository's static analysis still reports problems your changes introduced. Fix them before finishing."
private const val MAX_FINDINGS = 15
private const val MAX_MESSAGE = 300
private const val MAX_DISCOVERED = 40
private const val MAX_REVIEWED = 400
private const val MAX_REVIEWED_COMPILING = 40
private val COMPILING = setOf("detekt-tr", "lint")
private const val MAX_FILE_BYTES = 1_000_000L

private val HEARD_WITHIN = Duration.ofSeconds(4)

private val CLOCK_MARGIN = Duration.ofSeconds(2)
private val SOURCE_SUFFIXES = listOf(".kt", ".kts", ".java", ".proto", ".toml")
private val PLAIN_WORD = Regex("""[\w@%+=:,./-]+""")

private fun word(text: String): String =
    if (PLAIN_WORD.matches(text)) text else "'${text.replace("'", "'\\''")}'"
