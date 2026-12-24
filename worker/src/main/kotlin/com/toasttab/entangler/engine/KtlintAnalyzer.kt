package com.toasttab.entangler.engine

import java.util.function.Function

internal class KtlintAnalyzer(private val host: Host) : Analyzer {
    override val id = "ktlint"
    private val loaders = Loaders(LOADER_LIMIT, host.disk)

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        val profile = worktree.profile.ktlint ?: return Plan.NotApplicable
        if (!profile.files.covers(target.relPath)) {
            return Plan.NotApplicable
        }
        val tool = host.toolchain.tool(worktree, profile.version) ?: return Plan.Skip("tool", "ktlint is not fetched yet")
        val rules = host.toolchain.built(worktree, profile.rules)
        if (profile.rules != null && rules == null) {
            return Plan.Skip("rules", "no worktree has built ${profile.rules.path}")
        }
        val bridge = host.home.bridges.resolve("bridge-ktlint.jar")
        if (!disk.exists(bridge)) {
            return Plan.Skip("bridge", "the ktlint bridge is not built")
        }
        val editorConfig = worktree.root.resolve(profile.editorConfig)
        val fetched = disk.jars(tool) + listOf(bridge)
        val built = listOfNotNull(rules)
        val settings = disk.identity(listOf(editorConfig))
        return Plan.Run("${disk.stamp(fetched)}#${disk.identity(built)}#$settings", null, null) {
            timed {
                val hosted = loaders.get(fetched, built)
                val bridge = hosted.part<Function<Map<String, Any?>, Map<String, Any?>>>("bridge", BRIDGE)
                val request = mapOf("content" to target.content, "path" to target.real.toString(), "editorConfig" to editorConfig.toString(), "settings" to settings)
                val reply = withContextLoader(hosted.loader) { bridge.apply(request) }
                val findings =
                    (reply["errors"] as List<*>).map { it as List<*> }
                        .map { Finding(id, it[2] as String, it[3] as String, (it[0] as String).toInt(), (it[1] as String).toInt()) }
                val all = if (findings.isEmpty() && reply["clean"] != true) listOf(Finding(id, "format", "ktlint would reformat this file", 0, 0)) else findings
                Verdict(Outcome.OK, all)
            }
        }
    }
}

private const val BRIDGE = "com.toasttab.entangler.bridge.ktlint.KtlintBridge"
private const val LOADER_LIMIT = 2
