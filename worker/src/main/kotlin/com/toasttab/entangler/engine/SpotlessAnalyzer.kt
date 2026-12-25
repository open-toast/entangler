package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.Bridge
import com.toasttab.entangler.workspace.SPOTLESS
import com.toasttab.entangler.workspace.SpotlessFormat
import com.toasttab.entangler.workspace.StepState
import java.nio.file.Path
import kotlin.io.path.name

internal class SpotlessAnalyzer(
    private val host: Host
) : Analyzer {
    private sealed interface Prepared

    private class Step(
        val name: String,
        val id: String,
        val state: StepState,
        val local: Map<String, String>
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
        val settings: String
    ) : Prepared

    private class Unable(
        val plan: Plan
    ) : Prepared

    private class Result(
        val content: String,
        val findings: List<Finding>,
        val failed: String?
    )

    override val id = SPOTLESS
    private val loaders = Loaders(LOADER_LIMIT)

    override fun plan(target: Target): Plan {
        val setup =
            when (val prepared = prepare(target)) {
                is Unable -> return prepared.plan
                is Setup -> prepared
            }
        return Plan.Run("${setup.loader}#${setup.settings}", null, null) {
            timed {
                val results = setup.formats.map { run(setup, it, target, target.content) }
                val failed = results.firstNotNullOfOrNull { it.failed }
                if (failed == null) Verdict(Outcome.OK, results.flatMap { it.findings }) else Verdict(Outcome.FAILED, emptyList(), failed)
            }
        }
    }

    fun format(target: Target): Formatting {
        val setup =
            when (val prepared = prepare(target)) {
                is Unable -> return (prepared.plan as? Plan.Skip)?.let { Formatting.Unable(it.reason) } ?: Formatting.NotCovered
                is Setup -> prepared
            }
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

    private fun prepare(target: Target): Prepared {
        val worktree = target.worktree
        val disk = host.disk
        val wiring = host.wirings.of(worktree)
        val (spotless, covering) = wiring.spotless(target.relPath) ?: return Unable(Plan.NotApplicable)
        covering.firstOrNull { it.unable != null }?.let {
            return skip("steps", "the last sync could not read the steps of Spotless's ${it.name} format: ${it.unable}")
        }
        covering.firstOrNull { it.encoding != UTF_8 }?.let {
            return skip("encoding", "Spotless reads the files of its ${it.name} format as ${it.encoding}, and files are read as $UTF_8 here")
        }
        val bridge = disk.jars(host.home.bridges).filter { jar -> jar.name == BRIDGE_JAR || BESIDE.any(jar.name::startsWith) }
        if (bridge.none { it.name == BRIDGE_JAR }) {
            return skip("bridge", "the Spotless bridge is not built")
        }
        val lib = spotless.lib.map { fetched(worktree.root, it) ?: return gone(it) }
        val formats = covering.map { format ->
            Format(
                format.name,
                endingOf(format),
                format.steps.map {
                    step(target, it.name, it.state)
                        ?: return missing(it.state)
                }
            )
        }
        val steps = formats.flatMap { it.steps }
        steps.flatMap { it.state.fetched }.distinct().firstOrNull { !disk.exists(Path.of(it)) }?.let { return gone(it) }
        steps.flatMap { it.local.entries }.firstOrNull { (inside, file) -> inside.endsWith(JAR) && !disk.exists(Path.of(file)) }?.let {
            return skip("rules", "no worktree has built ${it.key}")
        }
        val local = steps.flatMap { it.local.values }.distinct().map(Path::of)
        val named = formats.joinToString(",") { format -> "${format.name}:${format.ending.length}:${format.steps.joinToString("+") { it.id }}" }
        return Setup(
            loaded = lib + bridge,
            loader = "${disk.stamp(lib + bridge)}#${disk.identity(local.filter(::isJar))}",
            formats = formats,
            settings = "$named#${disk.identity(local.filterNot(::isJar))}",
        )
    }

    private fun step(target: Target, name: String, id: String): Step? {
        val state = host.wirings.of(target.worktree).state(id) ?: return null
        val root = target.worktree.root
        val local =
            state.local.associateWith { inside ->
                (if (inside.endsWith(JAR)) host.toolchain.built(target.worktree, inside) else null) ?: root.resolve(inside)
            }
        return Step(name, id, state, local.mapValues { it.value.toString() })
    }

    private fun run(setup: Setup, format: Format, target: Target, content: String): Result =
        if (format.steps.any { it.name in READ_THE_FILE }) {
            host.shadows.create(target.relPath, content).use { run(setup, format, target, content, it.file) }
        } else {
            run(setup, format, target, content, null)
        }

    private fun run(setup: Setup, format: Format, target: Target, content: String, copy: Path?): Result {
        val hosted = loaders.get(setup.loader, setup.loaded)
        val bridge = hosted.part<Bridge>("bridge", BRIDGE)
        val request =
            mapOf(
                "content" to content,
                "path" to target.real.toString(),
                "root" to target.worktree.root.toString(),
                "ending" to format.ending,
                "steps" to
                    format.steps.map {
                        mapOf(
                            "name" to it.name,
                            "id" to it.id,
                            "bytes" to it.state.bytes,
                            "local" to it.local,
                            "file" to copy?.takeIf { _ -> it.name in READ_THE_FILE }?.toString(),
                        )
                    },
            )
        val reply = withContextLoader(hosted.loader) { bridge.apply(request) }
        (reply["unable"] as String?)?.let { return Result(content, emptyList(), "Spotless's ${format.name} format could not be read: $it") }
        (reply["failed"] as List<*>).firstOrNull()?.let { it as List<*> }?.let {
            return Result(content, emptyList(), "Spotless's ${it[0]} step could not work on the file: ${(it[1] as String).take(SHOWN_LENGTH)}")
        }
        val formatted = reply["content"] as String
        val lints =
            (reply["lints"] as List<*>).map { it as List<*> }.map {
                Finding(id, it[2] as String, it[3] as String, (it[1] as String).toInt().coerceAtLeast(0), 0)
            }
        val steps = (reply["changed"] as List<*>).joinToString(", ")
        return Result(formatted, lints + listOfNotNull(unformatted(content, formatted, steps)), null)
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
        (if (path.startsWith('/')) Path.of(path) else root.resolve(path)).takeIf(host.disk::exists)

    private fun isJar(file: Path): Boolean =
        file.name.endsWith(JAR)

    private fun skip(code: String, reason: String): Unable =
        Unable(Plan.Skip(code, reason))

    private fun gone(jar: String): Unable =
        skip("jars", "${jar.substringAfterLast('/')} that Gradle fetched for Spotless is gone: run bin/entangle sync")

    private fun missing(state: String): Unable =
        skip("steps", "the synced model does not hold the Spotless step $state: run bin/entangle sync")
}

private const val BRIDGE = "com.toasttab.entangler.bridge.spotless.SpotlessBridge"
private const val BRIDGE_JAR = "bridge-spotless.jar"

private val BESIDE = listOf("kotlin-stdlib-", "slf4j-api-", "slf4j-nop-")
private const val LOADER_LIMIT = 2
private const val JAR = ".jar"
private const val UTF_8 = "UTF-8"

private val READ_THE_FILE = setOf("buf")
