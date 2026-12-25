package com.toasttab.entangler.engine

import com.toasttab.entangler.workspace.SPOTLESS
import com.toasttab.entangler.workspace.SpotlessFormat
import com.toasttab.entangler.workspace.StepState
import java.nio.file.Path
import java.util.function.Function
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
        val rules: String,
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
    private val loaders = Loaders(LOADER_LIMIT, host.disk)

    override fun plan(target: Target): Plan {
        val setup =
            when (val prepared = prepare(target)) {
                is Unable -> return prepared.plan
                is Setup -> prepared
            }
        return Plan.Run("${host.disk.stamp(setup.loaded)}#${setup.rules}#${setup.settings}", null, null) {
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
                is Unable -> return Formatting.Unable((prepared.plan as? Plan.Skip)?.reason ?: "Spotless does not cover this file")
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
        val local = steps.flatMap { it.local.values }.distinct().map(Path::of)
        val named = formats.joinToString(",") { format -> "${format.name}:${format.ending.length}:${format.steps.joinToString("+") { it.id }}" }
        return Setup(
            loaded = lib + bridge,
            rules = disk.identity(local.filter(::isJar)),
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

    private fun run(setup: Setup, format: Format, target: Target, content: String): Result {
        val hosted = loaders.get(setup.loaded, emptyList(), setup.rules)
        val bridge = hosted.part<Function<Map<String, Any?>, Map<String, Any?>>>("bridge", BRIDGE)
        val request =
            mapOf(
                "content" to content,
                "path" to target.real.toString(),
                "root" to target.worktree.root.toString(),
                "ending" to format.ending,
                "steps" to format.steps.map { mapOf("name" to it.name, "id" to it.id, "bytes" to it.state.bytes, "local" to it.local) },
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

    private fun unformatted(content: String, formatted: String, steps: String): Finding? {
        if (formatted == content) {
            return null
        }
        if (steps.isEmpty()) {
            return Finding(id, UNFORMATTED, "Spotless would change the line endings of this file", 0, 0)
        }
        val before = content.lines()
        val after = formatted.lines()
        val first = before.indices.firstOrNull { before[it] != after.getOrNull(it) } ?: before.size
        val reads = after.getOrNull(first)?.trim()?.take(SHOWN_LENGTH)
        val change = if (reads == null) "which it would remove" else "which would read: $reads"
        return Finding(id, UNFORMATTED, "Spotless's $steps would rewrite this file, starting at this line, $change", first + 1, 0)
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

internal sealed interface Formatting {
    class Unable(
        val reason: String
    ) : Formatting

    /**
     * The formatted file and any errors the formatter couldn't fix.
     *
     * @property content the file contents after formatting
     * @property uncorrected errors the formatter couldn't fix, with positions in [content]
     */
    class Done(
        val content: String,
        val uncorrected: List<Finding>
    ) : Formatting {
        /** Returns each uncorrected error followed by the corresponding line of [content] if it's available and nonblank. */
        fun uncorrectedLines(): List<String> {
            val formatted = content.lines()
            return uncorrected.flatMap { error ->
                val line = formatted.getOrNull(error.line - 1)?.trim()?.take(SHOWN_LENGTH)?.takeIf { it.isNotEmpty() }
                listOfNotNull("${error.rule}: ${error.message.take(SHOWN_LENGTH)}", line?.let { "  $it" })
            }
        }
    }
}

internal const val UNFORMATTED = "format"

private const val BRIDGE = "com.toasttab.entangler.bridge.spotless.SpotlessBridge"
private const val BRIDGE_JAR = "bridge-spotless.jar"

private val BESIDE = listOf("kotlin-stdlib-", "slf4j-api-", "slf4j-nop-")
private const val LOADER_LIMIT = 2
private const val JAR = ".jar"
private const val UTF_8 = "UTF-8"
private const val SHOWN_LENGTH = 240
