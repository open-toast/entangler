package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.DetektProtocol
import com.toasttab.entangler.bridge.protocol.DetektRequest
import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.Tool
import java.nio.file.Path
import java.time.Duration

internal class DetektAnalyzer(
    override val id: String,
    private val full: Boolean,
    private val host: Host,
    private val loaders: Loaders
) : Analyzer {
    private class Inputs(
        val target: Target,
        val toolClasspath: List<Path>,
        val toolStamp: String,
        val plugins: List<Path>,
        val configs: List<Path>,
        val baseline: Path?,
        val buildUponDefaultConfig: Boolean,
        val classpath: ModuleClasspath?,
        val jvmTarget: String?,
        val setup: String,
    )

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        val wiring = host.wirings.of(worktree)
        val (project, task) = wiring.detekt(target.relPath, full) ?: return Plan.NotApplicable
        val detekt = project.detekt ?: return Plan.NotApplicable
        val version = detekt.version ?: return Plan.Skip("tool", "the build does not say which detekt ${task.name} runs")
        val tool =
            host.toolchain.tool(Tool.DETEKT, wiring.version(Tool.DETEKT, version)) ?: return Plan.Skip("tool", "detekt is not fetched yet")
        val plugins =
            detekt.plugins.flatMap { plugin ->
                val compose = Tool.COMPOSE_DETEKT.version(plugin)
                when {
                    compose != null ->
                        disk.jars(
                            host.toolchain.tool(Tool.COMPOSE_DETEKT, wiring.version(Tool.COMPOSE_DETEKT, compose))
                                ?: return Plan.Skip("tool", "compose rules are not fetched yet")
                        )

                    plugin.endsWith(
                        ".jar"
                    ) -> listOf(host.toolchain.built(worktree, plugin) ?: return Plan.Skip("rules", "no worktree has built $plugin"))

                    else -> return Plan.Skip("rules", "detekt plugin $plugin is not one this tool fetches")
                }
            }
        val classpath = if (full) host.classpath(target) { return it } else null
        val configs = task.configs.map { worktree.root.resolve(it) }.filter(disk::exists)
        if (configs.isEmpty() && task.configs.isNotEmpty()) {
            return Plan.Skip("config", "${worktree.root} has none of the configs of ${task.name}")
        }
        val baseline = task.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val bridge = host.home.bridges.resolve("bridge-detekt.jar")
        val toolClasspath = disk.jars(tool) + listOf(bridge)
        val toolStamp = disk.stamp(listOf(tool, bridge))
        val setup =
            sha256(
                listOf(
                    full,
                    disk.identity(plugins),
                    disk.identity(configs),
                    task.buildUponDefaultConfig,
                    classpath?.identity,
                    task.jvmTarget
                ).joinToString("|")
            )
        val inputs =
            Inputs(target, toolClasspath, toolStamp, plugins, configs, baseline, task.buildUponDefaultConfig, classpath, task.jvmTarget, setup)
        val fingerprint = listOf(toolStamp, setup, disk.identity(listOf(baseline))).joinToString("#")
        return Plan.Run(fingerprint, classpath?.let { "detekt:$setup" }, classpath?.let { "$id:${it.origin}" }) { timed { bridge(inputs) } }
    }

    override fun trim(idle: Duration, keep: Int) {
        loaders.ask(BRIDGE) { it.trim(full, idle, if (full) keep else LIGHT_SETUP_LIMIT) }
    }

    override fun kept(): String =
        "${loaders.ask(BRIDGE) { it.count(full) }.sum()} sessions"

    private fun bridge(inputs: Inputs): Verdict {
        val target = inputs.target
        val classpath = inputs.classpath
        val request =
            DetektRequest(
                setup = inputs.setup,
                limit = if (full) host.settings.sessionLimit else LIGHT_SETUP_LIMIT,
                full = full,
                basePath = target.worktree.root.toString(),
                relPath = target.relPath,
                content = target.content,
                configs = inputs.configs.map { it.toString() },
                buildUponDefaultConfig = inputs.buildUponDefaultConfig,
                plugins = inputs.plugins.map { it.toString() },
                pluginsName = host.disk.identity(inputs.plugins),
                classpath = classpath?.let { (it.boot + it.entries).map(Path::toString) }.orEmpty(),
                friends = classpath?.friends.orEmpty().map { it.toString() },
                jvmTarget = inputs.jvmTarget,
                baseline = inputs.baseline?.let { host.baselines.detekt(it, target.fileName).toString() },
            )
        val reply = loaders.use(inputs.toolStamp, inputs.toolClasspath) { it.ask(BRIDGE) { bridge -> bridge.analyze(request) } }
        val findings =
            reply.issues.filter { it.severity == "Error" && !it.suppressed }
                .map { Finding(id, it.rule, it.message, it.line, it.column) }
                .sortedWith(FINDING_ORDER)
        val first = reply.errors.firstOrNull() ?: return Verdict(Outcome.OK, findings, cold = !reply.reused)
        return Verdict(
            Outcome.DEGRADED,
            findings,
            "${reply.errors.size} compiler errors, first at ${first.line}:${first.column} ${first.message.take(160)}",
            !reply.reused
        )
    }
}

private val FINDING_ORDER = compareBy<Finding>({ it.line }, { it.column }, { it.rule }, { it.message })
private val BRIDGE = BridgeClass(DetektProtocol::class.java, "com.toasttab.entangler.bridge.detekt.DetektBridge")
private const val LIGHT_SETUP_LIMIT = 4
