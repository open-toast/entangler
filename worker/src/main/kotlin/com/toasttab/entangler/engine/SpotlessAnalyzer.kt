package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.SpotlessFormatted
import com.toasttab.entangler.bridge.protocol.SpotlessProtocol
import com.toasttab.entangler.bridge.protocol.SpotlessRequest
import com.toasttab.entangler.bridge.protocol.SpotlessUnreadable
import com.toasttab.entangler.workspace.SPOTLESS
import com.toasttab.entangler.workspace.SpotlessFormat
import com.toasttab.entangler.workspace.StepState
import com.toasttab.entangler.workspace.Wiring
import java.nio.file.Path
import kotlin.io.path.name

internal class SpotlessAnalyzer(
    private val host: Host
) : Analyzer {
    private class Step(
        val name: String,
        val id: String,
        val state: StepState,
        val local: Map<String, Path>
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
    )

    private class Result(
        val content: String,
        val findings: List<Finding>,
        val failed: String?
    )

    override val id = SPOTLESS
    private val loaders = Loaders(SpotlessProtocol::class.java, "com.toasttab.entangler.bridge.spotless.SpotlessBridge")

    override fun plan(target: Target): Plan {
        val setup = prepare(target) { return it }
        return Plan.Run("${setup.loader}#${setup.settings}", null) {
            val results = setup.formats.map { run(setup, it, target, target.content) }
            val failed = results.firstNotNullOfOrNull { it.failed }
            if (failed == null) Verdict(Outcome.OK, results.flatMap { it.findings }) else Verdict(Outcome.FAILED, emptyList(), failed)
        }
    }

    fun format(target: Target): Formatting {
        val setup = prepare(target) { return it.formatting() }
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
        val worktree = target.worktree
        val disk = host.disk
        val wiring = host.wirings.of(worktree)
        val (spotless, covering) = wiring.spotless(target.relPath) ?: otherwise(Plan.NotApplicable)
        covering.firstOrNull { it.unable != null }?.let {
            otherwise(Plan.Skip("steps", "the last sync could not read the steps of Spotless's ${it.name} format: ${it.unable}"))
        }
        covering.firstOrNull { it.encoding != UTF_8 }?.let {
            otherwise(
                Plan.Skip("encoding", "Spotless reads the files of its ${it.name} format as ${it.encoding}, and files are read as $UTF_8 here")
            )
        }
        val bridge = disk.jars(host.home.bridges).filter { jar -> jar.name == BRIDGE_JAR || BESIDE.any(jar.name::startsWith) }
        if (bridge.none { it.name == BRIDGE_JAR }) {
            otherwise(Plan.Skip("bridge", "the Spotless bridge is not built"))
        }
        val lib = spotless.lib.map { fetched(worktree.root, it) ?: otherwise(gone(it)) }
        val formats = covering.map { format ->
            Format(format.name, endingOf(format), format.steps.map { step(target, wiring, it.name, it.state) ?: otherwise(missing(it.state)) })
        }
        val steps = formats.flatMap { it.steps }
        steps.flatMap { it.state.fetched }.distinct().firstOrNull { !disk.exists(Path.of(it)) }?.let { otherwise(gone(it)) }
        steps.flatMap { it.local.entries }.firstOrNull { (inside, file) -> inside.endsWith(JAR) && !disk.exists(file) }?.let {
            otherwise(Plan.Skip("rules", "no worktree has built ${it.key}"))
        }
        val local = steps.flatMap { it.local.values }.distinct()
        val named =
            formats.joinToString(",") { format -> "${format.name}:${format.ending.map(Char::code)}:${format.steps.joinToString("+") { it.id }}" }
        val configs = editorConfigs(worktree.root.resolve(target.relPath)).associate { it.toString() to disk.identity(listOf(it)) }
        return Setup(
            loaded = lib + bridge,
            loader = "${disk.stamp(lib + bridge)}#${disk.identity(local.filter(::isJar))}",
            formats = formats,
            settings = "$named#${disk.identity(local.filterNot(::isJar))}#${configs.values.joinToString("|")}",
            configs = configs,
        )
    }

    private fun step(target: Target, wiring: Wiring, name: String, id: String): Step? {
        val state = wiring.state(id) ?: return null
        val root = target.worktree.root
        val local =
            state.local.associateWith { inside ->
                (if (inside.endsWith(JAR)) host.toolchain.built(target.worktree, inside) else null) ?: root.resolve(inside)
            }
        return Step(name, id, state, local)
    }

    private fun run(setup: Setup, format: Format, target: Target, content: String): Result =
        if (format.steps.any { it.name in READ_THE_FILE }) {
            host.shadows.copy(target.relPath, content) { run(setup, format, target, content, it) }
        } else {
            run(setup, format, target, content, null)
        }

    private fun run(setup: Setup, format: Format, target: Target, content: String, copy: Path?): Result {
        val request =
            SpotlessRequest(
                content = content,
                path = target.worktree.root.resolve(target.relPath).toString(),
                root = target.worktree.root.toString(),
                ending = format.ending,
                steps =
                format.steps.map {
                    val local = it.local.mapValues { (_, file) -> file.toString() }
                    SpotlessRequest.Step(it.name, it.id, it.state.bytes, local, copy?.takeIf { _ -> it.name in READ_THE_FILE }?.toString())
                },
                configs = setup.configs,
            )
        val reply =
            when (val answer = loaders.ask(setup.loader, setup.loaded) { it.format(request) }) {
                is SpotlessUnreadable -> return Result(
                    content,
                    emptyList(),
                    "Spotless's ${format.name} format could not be read: ${answer.reason}"
                )

                is SpotlessFormatted -> answer
            }
        reply.failed.firstOrNull()?.let {
            return Result(content, emptyList(), "Spotless's ${it.step} step could not work on the file: ${it.reason.take(SHOWN_LENGTH)}")
        }
        val lints = reply.lints.map { Finding(id, it.code, it.detail, it.line.coerceAtLeast(0), 0) }
        val steps = reply.changed.joinToString(", ")
        return Result(reply.content, lints + listOfNotNull(unformatted(content, reply.content, steps)), null)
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
        root.resolve(path).takeIf(host.disk::exists)

    private fun isJar(file: Path): Boolean =
        file.name.endsWith(JAR)

    private fun gone(jar: String): Plan =
        Plan.Skip("jars", "${jar.substringAfterLast('/')} that Gradle fetched for Spotless is gone: run bin/entangle sync")

    private fun missing(state: String): Plan =
        Plan.Skip("steps", "the synced model does not hold the Spotless step $state: run bin/entangle sync")
}

internal fun editorConfigs(file: Path): List<Path> =
    generateSequence(file.parent) { it.parent }.map { it.resolve(EDITORCONFIG) }.toList()

private const val BRIDGE_JAR = "bridge-spotless.jar"
private const val EDITORCONFIG = ".editorconfig"

private val BESIDE = listOf("kotlin-stdlib-", "slf4j-api-", "slf4j-nop-")
private const val JAR = ".jar"
private const val UTF_8 = "UTF-8"

private val READ_THE_FILE = setOf("buf")
