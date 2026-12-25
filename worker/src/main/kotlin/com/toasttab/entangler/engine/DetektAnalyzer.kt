package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.Bridge
import com.toasttab.entangler.bridge.Reply
import com.toasttab.entangler.bridge.Request
import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.Tool
import java.io.File
import java.nio.file.Path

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

    private val breaker = Breaker(BRIDGE_FAILURE_LIMIT, BRIDGE_REST_MILLIS)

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
        if (configs.isEmpty()) {
            return Plan.Skip("config", "${worktree.root} has none of the configs of ${task.name}")
        }
        val baseline = task.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val bridge = host.home.bridges.resolve("bridge-detekt.jar").takeIf(disk::exists)
        val path =
            when {
                bridge == null || !breaker.allows() -> EnginePath.CLI
                target.verify -> EnginePath.VERIFY
                else -> EnginePath.BRIDGE
            }
        val toolClasspath = disk.jars(tool) + listOfNotNull(bridge)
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
        val context = if (full && path == EnginePath.BRIDGE) target.contextHash else ""
        val fingerprint = listOf(path.name, toolStamp, setup, disk.identity(listOf(baseline)), context).joinToString("#")
        val lane =
            when {
                path == EnginePath.CLI -> CLI_LANE
                full -> "detekt:$setup"
                else -> null
            }
        return Plan.Run(fingerprint, lane, classpath?.takeIf { path == EnginePath.BRIDGE }?.let { "$id:${it.origin}" }) {
            timed {
                when (path) {
                    EnginePath.CLI -> cli(inputs)
                    EnginePath.BRIDGE -> bridgeOrCli(inputs)
                    EnginePath.VERIFY -> verify(inputs)
                }
            }
        }
    }

    override fun trim(idleMillis: Long, keep: Int) {
        command(mapOf("command" to "trim", "full" to full, "idleMillis" to idleMillis, "keep" to if (full) keep else LIGHT_SETUP_LIMIT))
    }

    override fun kept(): String =
        "${command(mapOf("command" to "count", "full" to full)).sumOf { it["count"] as Int }} sessions"

    private fun command(request: Request): List<Reply> =
        loaders.all().map { hosted ->
            withContextLoader(hosted.loader) { hosted.part<Bridge>("bridge", BRIDGE).apply(request) }
        }

    private fun bridgeOrCli(inputs: Inputs): Verdict =
        try {
            bridge(inputs, inputs.target.context).also { breaker.succeeded() }
        } catch (failure: Throwable) {
            host.report("detekt bridge failed on ${inputs.target.relPath}, using the command-line runner: ${describe(failure)}")
            breaker.failed()
            cli(inputs)
        }

    private fun verify(inputs: Inputs): Verdict {
        val reference = cli(inputs)
        val difference =
            try {
                val fast = bridge(inputs, emptyList())
                when {
                    fast.outcome != reference.outcome ->
                        "outcome ${fast.outcome} (${fast.note}), reference ${reference.outcome} (${reference.note})"

                    fast.findings != reference.findings ->
                        "only bridge ${fast.findings - reference.findings.toSet()}, " +
                            "only reference ${reference.findings - fast.findings.toSet()}"

                    else -> null
                }
            } catch (failure: Throwable) {
                "bridge failed: ${describe(failure)}"
            }
        if (difference != null) {
            host.report("detekt verify mismatch on ${inputs.target.relPath} ($id): $difference")
        }
        return Verdict(
            reference.outcome,
            reference.findings,
            listOfNotNull(
                reference.note,
                difference?.let {
                    "MISMATCH $it"
                } ?: "verified"
            ).joinToString("; ")
        )
    }

    private fun bridge(inputs: Inputs, context: List<Source>): Verdict {
        val target = inputs.target
        val classpath = inputs.classpath
        val request =
            mapOf(
                "setup" to inputs.setup,
                "limit" to if (full) host.settings.sessionLimit else LIGHT_SETUP_LIMIT,
                "full" to full,
                "basePath" to target.worktree.root.toString(),
                "configs" to inputs.configs.map { it.toString() },
                "buildUponDefaultConfig" to inputs.buildUponDefaultConfig,
                "plugins" to inputs.plugins.map { it.toString() },
                "pluginsName" to host.disk.identity(inputs.plugins),
                "classpath" to classpath?.let { (it.boot + it.entries).map(Path::toString) }.orEmpty(),
                "friends" to classpath?.friends.orEmpty().map { it.toString() },
                "jvmTarget" to inputs.jvmTarget,
                "relPath" to target.relPath,
                "content" to target.content,
                "context" to context.filter { it.relPath.endsWith(".kt") }.map { listOf(it.relPath, it.content) },
                "baseline" to inputs.baseline?.let { host.baselines.detekt(it, target.fileName).toString() },
            )
        val hosted = loaders.get(inputs.toolStamp, inputs.toolClasspath)
        val reply =
            withContextLoader(hosted.loader) { hosted.part<Bridge>("bridge", BRIDGE).apply(request) }
        val findings =
            (reply["issues"] as List<*>).map { it as List<*> }
                .filter { it[4] == "Error" && it[5] == "false" }
                .map { Finding(id, it[0] as String, it[1] as String, (it[2] as String).toInt(), (it[3] as String).toInt()) }
                .sortedWith(FINDING_ORDER)
        val errors = (reply["errors"] as List<*>).map { it as List<*> }
        val cold = reply["reused"] == false
        if (errors.isEmpty()) {
            return Verdict(Outcome.OK, findings, cold = cold)
        }
        val first = errors.first()
        return Verdict(
            Outcome.DEGRADED,
            findings,
            "${errors.size} compiler errors, first at ${first[0]}:${first[1]} ${first[2].toString().take(160)}",
            cold
        )
    }

    private fun cli(inputs: Inputs): Verdict =
        host.shadows.create(inputs.target).use { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val args = mutableListOf("--input", shadow.file.toString(), "--base-path", shadow.root.toString())
            inputs.configs.forEach { args += listOf("--config", it.toString()) }
            if (inputs.buildUponDefaultConfig) {
                args += "--build-upon-default-config"
            }
            if (inputs.plugins.isNotEmpty()) {
                args += listOf("--plugins", inputs.plugins.joinToString(File.pathSeparator))
            }
            if (inputs.baseline != null) {
                args += listOf("--baseline", host.baselines.detekt(inputs.baseline, target.fileName).toString())
            }
            if (classpath != null) {
                args += listOf("--analysis-mode", "full")
                if (inputs.jvmTarget != null) {
                    args += listOf("--jvm-target", inputs.jvmTarget)
                }
                args += listOf("--classpath", (classpath.boot + classpath.entries).joinToString(File.pathSeparator))
                if (classpath.friends.isNotEmpty()) {
                    args += "-Xfriend-paths=${classpath.friends.joinToString(",")}"
                }
            }
            val loader = loaders.get(inputs.toolStamp, inputs.toolClasspath).loader
            val output = StringBuilder()
            val result =
                withContextLoader(loader) {
                    val runner = loader.loadClass("dev.detekt.cli.CliRunner")
                    val run = runner.getMethod("run", Array<String>::class.java, Appendable::class.java, Appendable::class.java)
                    run.invoke(runner.getDeclaredConstructor().newInstance(), args.toTypedArray(), output, output)
                }
            val container =
                result?.call("getContainer")
                    ?: return@use Verdict(
                        Outcome.FAILED,
                        emptyList(),
                        "${(result?.call("getError") as? Throwable)?.let(::describe)} ${output.take(300)}"
                    )
            val findings =
                (container.call("getIssues") as List<*>).filterNotNull().mapNotNull { issue ->
                    val suppressed = (issue.call("getSuppressReasons") as List<*>).isNotEmpty()
                    if (suppressed || issue.call("getSeverity").toString() != "Error") {
                        return@mapNotNull null
                    }
                    val source = issue.call("getLocation")!!.call("getSource")!!
                    Finding(
                        id,
                        issue.call("getRuleInstance")!!.call("getId").toString(),
                        issue.call("getMessage").toString(),
                        source.call("getLine") as Int,
                        source.call("getColumn") as Int
                    )
                }.sortedWith(FINDING_ORDER)
            val compilerErrors = COMPILER_ERRORS.find(output)?.groupValues?.get(1)?.toInt() ?: 0
            if (compilerErrors > 0) Verdict(Outcome.DEGRADED, findings, "$compilerErrors compiler errors") else Verdict(Outcome.OK, findings)
        }

    private fun describe(failure: Throwable): String {
        val cause = generateSequence(failure) { it.cause }.last()
        return "$cause at ${cause.stackTrace.take(4).joinToString(" < ")}"
    }
}

private val COMPILER_ERRORS = Regex("""There were (\d+) compiler errors""")
private val FINDING_ORDER = compareBy<Finding>({ it.line }, { it.column }, { it.rule }, { it.message })
private const val BRIDGE = "com.toasttab.entangler.bridge.detekt.DetektBridge"
private const val CLI_LANE = "detekt-cli"
private const val BRIDGE_FAILURE_LIMIT = 3
private const val BRIDGE_REST_MILLIS = 300_000L
private const val LIGHT_SETUP_LIMIT = 4
