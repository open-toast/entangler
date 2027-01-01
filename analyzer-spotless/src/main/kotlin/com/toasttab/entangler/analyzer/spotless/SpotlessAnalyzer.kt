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

package com.toasttab.entangler.analyzer.spotless

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Formatting
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.SHOWN_LENGTH
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.UNFORMATTED
import com.toasttab.entangler.analyzer.api.Unanswered
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.awaiting
import com.toasttab.entangler.analyzer.api.formatting
import com.toasttab.entangler.analyzer.api.gitReads
import com.toasttab.entangler.analyzer.api.partial
import com.toasttab.entangler.analyzer.api.rewritten
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.api.unanswered
import com.toasttab.entangler.analyzer.api.unbuilt
import com.toasttab.entangler.analyzer.api.unlisted
import com.toasttab.entangler.analyzer.api.within
import com.toasttab.entangler.analyzer.spotless.settings.FAILED
import com.toasttab.entangler.analyzer.spotless.settings.SpotlessSettings
import java.nio.file.Path
import kotlin.io.path.name

internal class SpotlessAnalyzer(
    private val host: Host
) : Analyzer {
    private class Step(
        val name: String,
        val id: String,
        val state: StepState,
        val local: Map<String, Path>,
        val partial: String?,
        val unreported: List<String>,
    )

    private class Format(
        val name: String,
        val ending: String,
        val steps: List<Step>
    )

    private class Setup(
        val loaded: List<Path>,
        val loader: String,
        val formats: List<Format>,
        val settings: String,
        val configs: Map<String, String>,
        val whole: Boolean,
    )

    private class Result(
        val content: String,
        val findings: List<Finding>,
        val failed: String?
    )

    override val id = SPOTLESS
    override val cost = COST
    override val establishes = setOf(Ground.SOURCE)
    override val restsOn = emptySet<Ground>()
    override val standIn = SpotlessStandIn
    override val tooling = SpotlessTooling
    private val tools = host.tools.pool(SpotlessSettings::class.java)
    private val ratchet = Ratchet(host)

    override fun plan(target: Target): Plan =
        try {
            planned(target)
        } catch (silent: Unanswered) {
            unanswered(UNANSWERED.format(silent.why))
        }

    override fun reads(target: Target, changed: String): Boolean {
        val wiring = host.build.wiring(target.checkout)
        if (wiring.reads(target.relPath, changed)) {
            return true
        }
        val (spotless, covering) = wiring.spotless(target.relPath) ?: return host.build.resyncs(target.checkout, target.relPath, changed)
        val root = target.checkout.root
        val file = root.resolve(changed).normalize()
        val states = covering.flatMap { it.steps }.mapNotNull { wiring.state(it.state) }
        return gitReads(changed) ||
            file.startsWith(host.tools.directory) ||
            file in editorConfigs(root.resolve(target.relPath)) ||
            within(root, changed, spotless.lib + states.flatMap { it.local + it.fetched })
    }

    override fun format(target: Target): Formatting =
        try {
            reformatted(target)
        } catch (silent: Unanswered) {
            Formatting.Unable(UNANSWERED.format(silent.why))
        }

    private fun planned(target: Target): Plan {
        val setup = prepare(target) { return it }
        return Plan.Run("${setup.loader}#${setup.settings}", null) {
            val results = setup.formats.map { run(setup, it, target, target.content) }
            val failed = results.firstNotNullOfOrNull { it.failed }
            if (failed == null) {
                Verdict(Outcome.OK, results.flatMap { it.findings }, whole = setup.whole)
            } else {
                Verdict(Outcome.FAILED, emptyList(), failed)
            }
        }
    }

    private fun reformatted(target: Target): Formatting {
        val setup = prepare(target) { return if (it === UNCHECKED) Formatting.Done(target.content, emptyList()) else it.formatting() }
        var content = target.content
        val uncorrected = mutableListOf<Finding>()
        for (format in setup.formats) {
            val result = run(setup, format, target, content)
            result.failed?.let { return Formatting.Unable(it) }
            content = result.content
            uncorrected += result.findings.filter { it.rule != UNFORMATTED }
        }
        return Formatting.Done(content, uncorrected)
    }

    private inline fun prepare(target: Target, otherwise: (Plan) -> Nothing): Setup {
        val checkout = target.checkout
        val disk = host.files
        host.unlisted(checkout)?.let(otherwise)
        val wiring = host.build.wiring(checkout)
        val (spotless, covering) = wiring.spotless(target.relPath) ?: otherwise(host.awaiting(target, UNSYNCED) ?: Plan.NotApplicable)
        covering.firstOrNull { it.unable != null }?.let {
            otherwise(Plan.Skip("steps", "the last sync could not read the steps of Spotless's ${it.name} format: ${it.unable}"))
        }
        covering.firstOrNull { it.encoding != UTF_8 }?.let {
            otherwise(
                Plan.Skip("encoding", "Spotless reads the files of its ${it.name} format as ${it.encoding}, and files are read as $UTF_8 here")
            )
        }
        val bases = covering.mapNotNull { it.ratchet }.distinct().associateWith { ratchet.base(checkout.root, it) ?: otherwise(unknown(it)) }
        val checked = covering.filter { bases[it.ratchet]?.let { base -> ratchet.differs(checkout.root, base, target) } != false }
        if (checked.isEmpty()) {
            otherwise(UNCHECKED)
        }
        val half = disk.jars(host.tools.directory).filter { jar -> jar.name == TOOL_HALF || BESIDE.any(jar.name::startsWith) }
        if (half.none { it.name == TOOL_HALF }) {
            otherwise(Plan.Skip("tool", "the Spotless tool half is not built"))
        }
        val lib = spotless.lib.map { fetched(checkout.root, it) ?: otherwise(gone(it)) }
        val formats =
            checked.map { format ->
                Format(
                    format.name,
                    endingOf(format),
                    format.steps.map { step(target, wiring, format, it.name, it.state) ?: otherwise(missing(it.state)) }
                )
            }
        val steps = formats.flatMap { it.steps }
        steps.flatMap { it.state.fetched }.distinct().firstOrNull { !disk.exists(Path.of(it)) }?.let { otherwise(gone(it)) }
        steps.firstNotNullOfOrNull { it.partial }?.let { otherwise(Plan.Skip("rules", partial(it))) }
        steps.flatMap { it.local.entries }.firstOrNull { (inside, file) -> inside.endsWith(JAR) && !disk.exists(file) }?.let {
            otherwise(wiring.unbuilt("rules", it.key))
        }
        val local = steps.flatMap { it.local.values }.distinct()
        val named =
            formats.joinToString(",") { format ->
                "${format.name}:${format.ending.map(Char::code)}:${format.steps.joinToString("+") { "${it.id}${it.unreported}" }}"
            }
        val whole = checked.any { it.ratchet != null }
        val configs = editorConfigs(checkout.root.resolve(target.relPath)).associate { it.toString() to disk.identity(listOf(it)) }
        return Setup(
            loaded = lib + half,
            loader = "${disk.stamp(lib + half)}#${disk.identity(local.filter(::isJar))}",
            formats = formats,
            settings = "$named#${disk.identity(local.filterNot(::isJar))}#${configs.values.joinToString("|")}#$whole",
            configs = configs,
            whole = whole,
        )
    }

    private fun step(target: Target, wiring: Synced, format: SpotlessFormat, name: String, id: String): Step? {
        val state = wiring.state(id) ?: return null
        val root = target.checkout.root
        val jars = state.local.filter { it.endsWith(JAR) }
        val built = jars.mapNotNull { inside -> host.build.built(target.checkout, inside)?.let { inside to it } }
        val copies = built.associate { (inside, jar) -> inside to host.build.whole(jar) }
        val local = state.local.associateWith { inside -> copies[inside] ?: root.resolve(inside) }
        val partial = copies.entries.firstOrNull { it.value == null }?.key
        return Step(name, id, state, local, partial, format.unreported(target.relPath, name))
    }

    private fun run(setup: Setup, format: Format, target: Target, content: String): Result =
        if (format.steps.any { it.name in READ_THE_FILE }) {
            host.scratch.copy(target.relPath, content) { run(setup, format, target, content, it) }
        } else {
            run(setup, format, target, content, null)
        }

    private fun run(setup: Setup, format: Format, target: Target, content: String, copy: Path?): Result {
        val settings =
            SpotlessSettings(
                ending = format.ending,
                steps =
                format.steps.map {
                    val local = it.local.mapValues { (_, file) -> file.toString() }
                    val file = copy?.takeIf { _ -> it.name in READ_THE_FILE }?.toString()
                    SpotlessSettings.Step(it.name, it.id, it.state.bytes, local, file, it.unreported)
                },
                configs = setup.configs,
            )
        val request =
            ToolRequest(
                path = target.checkout.root.resolve(target.relPath).toString(),
                content = content,
                checkout = target.checkout.root.toString(),
                environment = "",
                limit = 0,
                settings = settings,
            )
        val reply = tools.ask(id, setup.loader, setup.loaded) { it.analyze(request) }
        val rewrite = reply.rewrite
        if (reply.outcome == ToolOutcome.UNABLE || rewrite == null) {
            return Result(content, emptyList(), "Spotless's ${format.name} format could not be read: ${reply.note}")
        }
        reply.findings.firstOrNull { it.severity == FAILED }?.let {
            return Result(content, emptyList(), "Spotless's ${it.rule} step could not work on the file: ${it.message.take(SHOWN_LENGTH)}")
        }
        val lints = reply.findings.map { Finding(id, it.rule, it.message, it.line.coerceAtLeast(0), 0) }
        val steps = rewrite.by.joinToString(", ")
        return Result(rewrite.content, lints + listOfNotNull(unformatted(content, rewrite.content, steps)), null)
    }

    private fun unformatted(content: String, formatted: String, steps: String): Finding? =
        if (formatted != content && steps.isEmpty()) {
            Finding(id, UNFORMATTED, "Spotless would change the line endings of this file", 0, 0)
        } else {
            rewritten(id, "Spotless's $steps", content, formatted)
        }

    private fun endingOf(format: SpotlessFormat): String =
        when (format.ending) {
            "WINDOWS" -> "\r\n"
            "MAC_CLASSIC" -> "\r"
            else -> "\n"
        }

    private fun fetched(root: Path, path: String): Path? =
        root.resolve(path).takeIf(host.files::exists)

    private fun isJar(file: Path): Boolean =
        file.name.endsWith(JAR)

    private fun unknown(ref: String): Plan =
        Plan.Skip("ratchet", "the build has Spotless ratchet from $ref, which git does not have here, so Spotless's tasks fail")

    private fun gone(jar: String): Plan =
        Plan.Skip("jars", "${jar.substringAfterLast('/')} that Gradle fetched for Spotless is gone: run bin/entangle sync", sync = true)

    private fun missing(state: String): Plan =
        Plan.Skip("steps", "the synced model does not hold the Spotless step $state: run bin/entangle sync", sync = true)
}

internal fun editorConfigs(file: Path): List<Path> =
    generateSequence(file.parent) { it.parent }.map { it.resolve(EDITORCONFIG) }.toList()

internal const val SPOTLESS = "spotless"

private val UNCHECKED: Plan = Plan.Run("unchecked", null) { Verdict(Outcome.OK, emptyList()) }

private const val UNSYNCED = "whether a Spotless format covers the file is known once"
private const val UNANSWERED = "git did not say whether Spotless checks the file: %s"
private const val COST = 10
private const val TOOL_HALF = "analyzer-spotless-tool.jar"
private const val EDITORCONFIG = ".editorconfig"

private val BESIDE = listOf("kotlin-stdlib-", "slf4j-api-", "slf4j-nop-")
private const val JAR = ".jar"
private const val UTF_8 = "UTF-8"

private val READ_THE_FILE = setOf("buf")

internal fun Synced.spotless(relPath: String): Pair<SpotlessWiring, List<SpotlessFormat>>? =
    nearest(relPath) { project ->
        project.spotless?.let { spotless -> spotless.formats(relPath).takeIf { it.isNotEmpty() }?.let { spotless to it } }
    }
