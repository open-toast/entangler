package com.toasttab.entangler.engine

import java.util.function.Function
import kotlin.io.path.exists

internal class KtlintAnalyzer(private val host: Host) : Analyzer {
    override val id = "ktlint"
    private val loaders = Loaders(1)

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val profile = worktree.profile.ktlint ?: return Plan.NotApplicable
        if (!profile.files.covers(target.relPath)) {
            return Plan.NotApplicable
        }
        val tool = host.toolchain.tool(worktree, profile.version) ?: return Plan.Skip("ktlint is not fetched yet")
        val rules = host.toolchain.built(worktree, profile.rules)
        if (profile.rules != null && rules == null) {
            return Plan.Skip("no worktree has built ${profile.rules.path}")
        }
        val bridge = host.home.bridges.resolve("bridge-ktlint.jar")
        if (!bridge.exists()) {
            return Plan.Skip("the ktlint bridge is not built")
        }
        val editorConfig = worktree.root.resolve(profile.editorConfig)
        val classpath = jars(tool) + listOfNotNull(rules, bridge)
        return Plan.Run("${stamp(*classpath.toTypedArray())}#${stamp(editorConfig)}") {
            timed {
                val hosted = loaders.get(classpath)
                val bridge = hosted.part<Function<Array<String>, Array<String>>>("bridge", BRIDGE)
                val lines = withContextLoader(hosted.loader) { bridge.apply(arrayOf(target.content, target.real.toString(), editorConfig.toString())) }
                val findings =
                    lines.drop(1).map { line ->
                        val (row, column, rule, detail) = line.split('\t', limit = 4)
                        Finding(id, rule, detail, row.toInt(), column.toInt())
                    }
                val all = if (findings.isEmpty() && lines.first() == "dirty") listOf(Finding(id, "format", "ktlint would reformat this file", 0, 0)) else findings
                Verdict(Outcome.OK, all)
            }
        }
    }
}

private const val BRIDGE = "com.toasttab.entangler.bridge.ktlint.KtlintBridge"
