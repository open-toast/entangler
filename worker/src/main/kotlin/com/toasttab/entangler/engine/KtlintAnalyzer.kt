package com.toasttab.entangler.engine

import com.toasttab.entangler.workspace.Tool
import java.nio.file.Path
import java.util.function.Function

internal class KtlintAnalyzer(
    private val host: Host
) : Analyzer {
    private sealed interface Prepared

    private class Setup(
        val fetched: List<Path>,
        val built: List<Path>,
        val editorConfig: Path,
        val overrides: Map<String, String?>,
        val settings: String
    ) : Prepared

    private class Unable(
        val plan: Plan
    ) : Prepared

    override val id = "ktlint"
    private val loaders = Loaders(LOADER_LIMIT, host.disk)

    override fun plan(target: Target): Plan {
        val setup =
            when (val prepared = prepare(target)) {
                is Unable -> return prepared.plan
                is Setup -> prepared
            }
        return Plan.Run("${host.disk.stamp(setup.fetched)}#${host.disk.identity(setup.built)}#${setup.settings}", null, null) {
            timed {
                val reply = ask(setup, target, false)
                val findings = errors(reply)
                val all = if (findings.isEmpty() &&
                    reply["clean"] != true
                ) {
                    listOf(Finding(id, "format", "ktlint would reformat this file", 0, 0))
                } else {
                    findings
                }
                Verdict(Outcome.OK, all)
            }
        }
    }

    fun format(target: Target): Formatting =
        when (val prepared = prepare(target)) {
            is Unable -> Formatting.Unable((prepared.plan as? Plan.Skip)?.reason ?: "ktlint does not cover this file")
            is Setup -> ask(prepared, target, true).let { reply -> Formatting.Done(reply["formatted"] as String, errors(reply)) }
        }

    private fun prepare(target: Target): Prepared {
        val worktree = target.worktree
        val disk = host.disk
        val wiring = host.wirings.of(worktree)
        val ktlint = wiring.ktlint(target.relPath) ?: return Unable(Plan.NotApplicable)
        val tool =
            host.toolchain.tool(Tool.KTLINT, wiring.version(Tool.KTLINT, ktlint.version))
                ?: return Unable(Plan.Skip("tool", "ktlint is not fetched yet"))
        val rules =
            ktlint.rules.map { rule ->
                when {
                    !rule.endsWith(
                        ".jar"
                    ) -> return Unable(Plan.Skip("rules", "Gradle could not fetch the ktlint rule set $rule at the last sync"))

                    rule.startsWith('/') ->
                        Path.of(rule).takeIf(disk::exists)
                            ?: return Unable(
                                Plan.Skip(
                                    "rules",
                                    "the ktlint rule set ${rule.substringAfterLast('/')} that Gradle fetched is gone: run bin/entangle sync"
                                )
                            )

                    else -> host.toolchain.built(worktree, rule) ?: return Unable(Plan.Skip("rules", "no worktree has built $rule"))
                }
            }
        val bridge = host.home.bridges.resolve("bridge-ktlint.jar")
        if (!disk.exists(bridge)) {
            return Unable(Plan.Skip("bridge", "the ktlint bridge is not built"))
        }
        val editorConfig = worktree.root.resolve(ktlint.editorConfig ?: EDITOR_CONFIG)
        val settings = disk.identity(listOf(editorConfig)) + if (ktlint.overridesKey.isEmpty()) "" else "#${ktlint.overridesKey}"
        return Setup(disk.jars(tool) + listOf(bridge), rules, editorConfig, ktlint.overrides, settings)
    }

    private fun ask(setup: Setup, target: Target, format: Boolean): Map<String, Any?> {
        val hosted = loaders.get(setup.fetched, setup.built)
        val bridge = hosted.part<Function<Map<String, Any?>, Map<String, Any?>>>("bridge", BRIDGE)
        val request =
            mapOf(
                "content" to target.content,
                "path" to target.real.toString(),
                "editorConfig" to setup.editorConfig.toString(),
                "overrides" to setup.overrides,
                "settings" to setup.settings,
                "format" to format,
            )
        return withContextLoader(hosted.loader) { bridge.apply(request) }
    }

    private fun errors(reply: Map<String, Any?>): List<Finding> =
        (reply["errors"] as List<*>).map {
            it as List<*>
        }.map { Finding(id, it[2] as String, it[3] as String, (it[0] as String).toInt(), (it[1] as String).toInt()) }
}

internal sealed interface Formatting {
    class Unable(
        val reason: String
    ) : Formatting

    class Done(
        val content: String,
        val uncorrected: List<Finding>
    ) : Formatting {
        fun uncorrectedLines(): List<String> {
            val formatted = content.lines()
            return uncorrected.flatMap { error ->
                val line = formatted.getOrNull(error.line - 1)?.trim()?.take(SHOWN_LENGTH)?.takeIf { it.isNotEmpty() }
                listOfNotNull("${error.rule}: ${error.message.take(SHOWN_LENGTH)}", line?.let { "  $it" })
            }
        }
    }
}

private const val BRIDGE = "com.toasttab.entangler.bridge.ktlint.KtlintBridge"
private const val LOADER_LIMIT = 2
private const val EDITOR_CONFIG = ".editorconfig"
private const val SHOWN_LENGTH = 240
