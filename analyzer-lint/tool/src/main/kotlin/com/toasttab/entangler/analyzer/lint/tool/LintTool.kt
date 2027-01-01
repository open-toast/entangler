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

package com.toasttab.entangler.analyzer.lint.tool

import com.android.ide.common.resources.ResourceRepository
import com.android.tools.lint.AnsweredVariant
import com.android.tools.lint.LintCliFlags
import com.android.tools.lint.PooledMain
import com.android.tools.lint.UastEnvironment
import com.android.tools.lint.checks.DesugaredMethodLookup
import com.android.tools.lint.client.api.CompositeIssueRegistry
import com.android.tools.lint.client.api.IssueRegistry
import com.android.tools.lint.client.api.JarFileIssueRegistry
import com.android.tools.lint.detector.api.AnsweredFolders
import com.android.tools.lint.model.LintModelVariant
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.shared.Copy
import com.toasttab.entangler.analyzer.shared.EventThread
import com.toasttab.entangler.analyzer.shared.Learned
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.Place
import com.toasttab.entangler.analyzer.shared.Places
import com.toasttab.entangler.analyzer.shared.PlatformEnd
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.Warnings
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.locks.ReentrantLock
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.withLock

/**
 * A bridge to lint's command-line interface for checking one Kotlin file at a time per compiler environment. It reuses the
 * environment for each classpath across requests. Requests for different environments can run concurrently.
 */
class LintTool internal constructor(
    private val leftovers: Leftovers,
    private val warnings: Warnings,
    private val hiding: (List<Any>, List<String>) -> Superseded,
) : ToolHalf<LintSettings>,
    AutoCloseable {
    constructor() : this(Leftovers.KNOWN, Warnings(System.err::println), ::Superseded)

    private val seats = Places(InstantSource.system(), Seat::dispose)

    init {
        AnsweredFolders.install()
        AnsweredVariant.install()
        EventThread.retire()
        PlatformEnd.opened()
    }

    override fun trim(idle: Duration): Int =
        seats.trim(idle)

    override fun release(environments: List<String>): Int =
        seats.release(environments)

    override fun count(): Int =
        seats.all().count { it.environment != null }

    override fun close() {
        seats.close()
        UastEnvironment.disposeApplicationEnvironment()
        PlatformEnd.closed()
    }

    override fun analyze(request: ToolRequest<LintSettings>): ToolReply {
        if (!AnsweredVariant.telling) {
            return ToolReply(ToolOutcome.UNABLE, UNTELLING, emptyList(), emptyList(), null, false)
        }
        val seat = seats.enter(request.environment) { Seat(request.environment) }
        try {
            return seat.turn.withLock {
                var reply: ToolReply? = null
                var runs = 0
                while (reply == null) {
                    runs++
                    reply = answer(seat, request, runs == RUNS)
                }
                reply
            }
        } finally {
            seats.leave(seat, request.limit)
        }
    }

    private fun answer(seat: Seat, request: ToolRequest<LintSettings>, last: Boolean): ToolReply? {
        val settings = request.settings
        val report = File(settings.report)
        val partial = settings.partial?.let(::File)
        partial?.deleteRecursively()
        partial?.mkdirs()
        val runs = mutableListOf<PooledMain>()
        val listing = Listing()
        val asks = ModelAsks()
        var exit = 0
        for (pass in if (partial == null) listOf(Pass.WHOLE) else listOf(Pass.ANALYSIS, Pass.REPORT)) {
            val main = main(seat, request, pass, listing, asks)
            runs += main
            exit = main.run((settings.args + pass.arguments).toTypedArray())
            check(main.served) { "lint did not analyze the in-memory content" }
            val failed = pass == Pass.ANALYSIS && exit != LintCliFlags.ERRNO_SUCCESS && exit != LintCliFlags.ERRNO_ERRORS
            if (main.won.isNotEmpty() || main.unread != null || failed) {
                break
            }
        }
        val reused = runs.first().reused
        val unread = runs.last().unread
        if (unread != null) {
            return ToolReply(ToolOutcome.UNABLE, skipped(request, unread), emptyList(), emptyList(), null, reused)
        }
        val won = runs.last().won
        if (won.isNotEmpty()) {
            val hides = seat.superseded?.blind == false
            seat.dispose()
            if (last || !hides) {
                return ToolReply(ToolOutcome.UNABLE, copied(request, won), emptyList(), emptyList(), null, reused)
            }
            seat.learned.learn(won)
            return null
        }
        if (!report.exists()) {
            return ToolReply(ToolOutcome.UNABLE, "lint exit $exit without a report", emptyList(), emptyList(), null, reused)
        }
        val gathered = runs.flatMap { it.gathered }
        val untold = listing.untold + asks.untold
        val told = issues(report).filter { it.rule !in untold }
        val findings = told.map { if (it.rule in gathered) it.copy(file = "", line = 0, column = 0) else it }
        if (runs.any { it.readManifest } && settings.manifestUnsure != null) {
            val note = "a check reads the merged manifest, and ${settings.manifestUnsure}"
            return ToolReply(ToolOutcome.UNSURE, note, findings, emptyList(), null, reused)
        }
        val unlisted = listing.unchecked.takeIf { it.isNotEmpty() }?.let { "$UNCHECKED${it.joinToString(", ")}$LISTING" }
        val unmodeled = asks.unchecked.takeIf { it.isNotEmpty() }?.let { "$UNMODELED${it.joinToString(", ")}$ASKING" }
        val note = listOfNotNull(unlisted, unmodeled).takeIf { it.isNotEmpty() }?.joinToString("; ")
        return ToolReply(ToolOutcome.TOLD, note, findings, emptyList(), null, reused, listing.unchecked + asks.unchecked)
    }

    private fun copied(request: ToolRequest<LintSettings>, won: Set<Copy>): String {
        val first = won.minWith(compareBy({ it.source }, { it.held }))
        val source = Path.of(first.source)
        val shown = if (source.startsWith(request.checkout)) Path.of(request.checkout).relativize(source) else source.fileName
        return "lint read ${first.held}, a compiled copy of $shown, in place of the file, and it could not be kept from the classpath"
    }

    private fun skipped(request: ToolRequest<LintSettings>, unread: Copy): String {
        val source = Path.of(unread.source)
        val shown = if (source.startsWith(request.checkout)) Path.of(request.checkout).relativize(source) else source
        return "lint skipped the file: the stale class ${unread.held} is hidden, and its source $shown could not be read"
    }

    private fun main(seat: Seat, request: ToolRequest<LintSettings>, pass: Pass, listing: Listing, asks: ModelAsks): PooledMain {
        val settings = request.settings
        return PooledMain(
            seat,
            File(settings.empty),
            File(request.path),
            request.content,
            Path.of(settings.origin),
            settings.beside.associate { Path.of(it.path) to it.content },
            settings.checkTestSources,
            settings.everyResource,
            settings.manifestUnsure == null,
            Surroundings(
                settings.sourceSet,
                settings.resources.map(::File),
                settings.resourcesStamp,
                settings.backported.map(::File),
                settings.folders.unitTests.map(::File),
                settings.folders.instrumentedTests.map(::File),
                settings.folders.testFixtures.map(::File),
                settings.model?.let(::File),
                settings.synced.mapTo(mutableSetOf(), ::File),
            ),
            pass,
            listing,
            asks,
            leftovers,
            warnings,
            hiding,
        )
    }

    private fun issues(report: File): List<ToolFinding> {
        val factory = DocumentBuilderFactory.newDefaultInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        val issues = factory.newDocumentBuilder().parse(report).documentElement.getElementsByTagName("issue")
        return (0 until issues.length).map { issues.item(it) as Element }.map { issue ->
            val location = issue.getElementsByTagName("location").item(0) as Element?
            ToolFinding(
                rule = issue.getAttribute("id"),
                message = issue.getAttribute("message"),
                file = location?.getAttribute("file").orEmpty(),
                line = location?.getAttribute("line")?.toIntOrNull() ?: 0,
                column = location?.getAttribute("column")?.toIntOrNull() ?: 0,
                severity = issue.getAttribute("severity"),
            )
        }
    }
}

private const val UNCHECKED = "lint here has one of the module's files, so it could not check "
private const val LISTING = ", whose checks list them"
private const val UNMODELED = "lint here has no lint model of the build for what these sources compile against now, so it could not check "
private const val ASKING = ", whose checks ask for one"

private const val RUNS = 3
private const val UNTELLING = "this lint's project cannot tell which checks ask for the build's lint model"

/**
 * The part of a lint run handled by one invocation of lint.
 *
 * @property arguments command-line arguments that select this part of the run
 */
enum class Pass(
    val arguments: List<String>
) {
    /** A single pass that analyzes and reports with the module's resources available throughout. */
    WHOLE(emptyList()),

    /** An analysis pass that saves unresolved results for the report pass. */
    ANALYSIS(listOf("--analyze-only")),

    /** A report pass that uses the results saved during analysis. */
    REPORT(listOf("--report-only")),
}

/** A slot for one compiler environment that only one run can use at a time. */
class Seat internal constructor(
    key: String
) : Place(key) {
    internal val turn = ReentrantLock(true)

    /** The compiler environment from a previous run, or null before the first run builds one and after a failed run. */
    @Volatile
    var environment: UastEnvironment? = null

    @Volatile
    internal var resources: Pair<String, ResourceRepository>? = null

    @Volatile
    internal var backported: Pair<List<File>, DesugaredMethodLookup>? = null

    @Volatile
    internal var model: Pair<File, LintModelVariant>? = null

    internal val learned = Learned()

    @Volatile
    internal var superseded: Superseded? = null

    /**
     * Keep a strong reference to each registry. Lint caches it through a soft reference, so under memory pressure GC can
     * clear it and cause lint to load the same jar in a new class loader.
     */
    @Volatile
    internal var checks: List<JarFileIssueRegistry> = emptyList()

    internal fun keep(registry: IssueRegistry) {
        checks = jars(registry)
    }

    private fun jars(registry: IssueRegistry): List<JarFileIssueRegistry> =
        when (registry) {
            is JarFileIssueRegistry -> listOf(registry)
            is CompositeIssueRegistry -> registry.registries.flatMap(::jars)
            else -> emptyList()
        }

    /** Releases the compiler environment if a run left one behind. */
    fun dispose() {
        environment?.dispose()
        environment = null
        superseded = null
        checks = emptyList()
        resources = null
        backported = null
        model = null
    }
}

/**
 * Inputs the build's lint task supplies alongside a Kotlin file's classpath.
 *
 * @property sourceSet lint's name for the file's source type, or an empty string if there's no Kotlin file
 * @property resources directories lint searches for the module's resources
 * @property resourcesStamp identifier for the contents of [resources]
 * @property backported files listing what the build desugars when core library desugaring is enabled
 * @property unitTests unit test source directories reported by lint's project
 * @property instrumentedTests instrumented test source directories reported by lint's project
 * @property testFixtures test fixture source directories reported by lint's project
 * @property model directory containing the build's lint model for the file's compile classpath, or null if there's no
 *     model
 * @property synced jars found on the build's compile classpath by a sync since the model was written
 */
class Surroundings(
    val sourceSet: String,
    val resources: List<File>,
    val resourcesStamp: String,
    val backported: List<File>,
    val unitTests: List<File>,
    val instrumentedTests: List<File>,
    val testFixtures: List<File>,
    val model: File?,
    val synced: Set<File>,
)
