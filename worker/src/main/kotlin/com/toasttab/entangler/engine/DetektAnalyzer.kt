package com.toasttab.entangler.engine

import com.toasttab.entangler.EnginePath
import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.ModuleClasspath
import java.io.File
import java.nio.file.Path
import java.util.function.Function

internal class DetektAnalyzer(override val id: String, private val full: Boolean, private val host: Host, private val loaders: Loaders) : Analyzer {
    private class Inputs(
        val target: Target,
        val toolClasspath: List<Path>,
        val plugins: List<Path>,
        val configs: List<Path>,
        val baseline: Path?,
        val buildUponDefaultConfig: Boolean,
        val classpath: ModuleClasspath?,
        val jvmTarget: String,
        val setup: String,
    )

    private val breaker = Breaker(BRIDGE_FAILURE_LIMIT, BRIDGE_REST_MILLIS)

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        val profile = worktree.profile.detekt ?: return Plan.NotApplicable
        val mode = (if (full) profile.full else profile.light) ?: return Plan.NotApplicable
        if (!mode.files.covers(target.relPath)) {
            return Plan.NotApplicable
        }
        val tool = host.toolchain.tool(worktree, profile.version) ?: return Plan.Skip("tool", "detekt is not fetched yet")
        val rules = host.toolchain.built(worktree, profile.rules)
        if (profile.rules != null && rules == null) {
            return Plan.Skip("rules", "no worktree has built ${profile.rules.path}")
        }
        val module = worktree.moduleOf(target.relPath)
        val marker = profile.composeMarker
        val compose = module != null && marker != null && disk.text(worktree.root.resolve("$module/build.gradle.kts"))?.contains(marker) == true
        val composeTool = if (compose) profile.composeVersion?.let { host.toolchain.tool(worktree, it) ?: return Plan.Skip("tool", "compose rules are not fetched yet") } else null
        val classpath = if (full) host.classpath(target) { return it } else null
        val configs = (mode.configs + if (compose) listOfNotNull(mode.composeConfig) else emptyList()).map { worktree.root.resolve(it) }.filter(disk::exists)
        if (configs.isEmpty()) {
            return Plan.Skip("config", "${worktree.root} has none of the profile's detekt configs")
        }
        val baseline = mode.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val bridge = host.home.bridges.resolve("bridge-detekt.jar").takeIf(disk::exists)
        val path = if (bridge == null || !breaker.allows()) EnginePath.CLI else host.settings.detektPath()
        val toolClasspath = disk.jars(tool) + listOfNotNull(bridge)
        val plugins = listOfNotNull(rules) + composeTool?.let(disk::jars).orEmpty()
        val setup = sha256(listOf(full, disk.identity(plugins), disk.identity(configs), mode.buildUponDefaultConfig, classpath?.identity, profile.jvmTarget).joinToString("|"))
        val inputs = Inputs(target, toolClasspath, plugins, configs, baseline, mode.buildUponDefaultConfig, classpath, profile.jvmTarget, setup)
        val context = if (full && path == EnginePath.BRIDGE) target.contextHash else ""
        val errors = if (full && target.compileCheck) ERRORS_ALWAYS else ""
        val fingerprint = listOf(path.name, disk.stamp(toolClasspath), setup, disk.identity(listOf(baseline)), context, errors).joinToString("#")
        val lane =
            when {
                path != EnginePath.BRIDGE -> CLI_LANE
                full -> "detekt:$setup"
                else -> null
            }
        return Plan.Run(fingerprint, lane) {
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

    private fun command(request: Map<String, Any?>): List<Map<String, Any?>> =
        loaders.all().map { hosted -> withContextLoader(hosted.loader) { hosted.part<Function<Map<String, Any?>, Map<String, Any?>>>("bridge", BRIDGE).apply(request) } }

    private fun bridgeOrCli(inputs: Inputs): Verdict =
        try {
            bridge(inputs, inputs.target.context, inputs.target.compileCheck).also { breaker.succeeded() }
        } catch (failure: Throwable) {
            host.report("detekt bridge failed on ${inputs.target.relPath}, using the command-line runner: ${describe(failure)}")
            breaker.failed()
            cli(inputs)
        }

    private fun verify(inputs: Inputs): Verdict {
        val reference = cli(inputs)
        val difference =
            try {
                val fast = bridge(inputs, emptyList(), compileCheck = true)
                when {
                    fast.outcome != reference.outcome -> "outcome ${fast.outcome} (${fast.note}), reference ${reference.outcome} (${reference.note})"
                    fast.findings != reference.findings -> "only bridge ${fast.findings - reference.findings.toSet()}, only reference ${reference.findings - fast.findings.toSet()}"
                    else -> null
                }
            } catch (failure: Throwable) {
                "bridge failed: ${describe(failure)}"
            }
        if (difference != null) {
            host.report("detekt verify mismatch on ${inputs.target.relPath} ($id): $difference")
        }
        return Verdict(reference.outcome, reference.findings, listOfNotNull(reference.note, difference?.let { "MISMATCH $it" } ?: "verified").joinToString("; "))
    }

    private fun bridge(inputs: Inputs, context: List<Source>, compileCheck: Boolean): Verdict {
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
                "errors" to if (compileCheck) ERRORS_ALWAYS else null,
            )
        val hosted = loaders.get(inputs.toolClasspath, emptyList())
        val reply = withContextLoader(hosted.loader) { hosted.part<Function<Map<String, Any?>, Map<String, Any?>>>("bridge", BRIDGE).apply(request) }
        val findings =
            (reply["issues"] as List<*>).map { it as List<*> }
                .filter { it[4] == "Error" && it[5] == "false" }
                .map { Finding(id, it[0] as String, it[1] as String, (it[2] as String).toInt(), (it[3] as String).toInt()) }
                .sortedWith(FINDING_ORDER)
        val errors = (reply["errors"] as List<*>?)?.map { it as List<*> }
        val cold = reply["reused"] == false
        if (errors.isNullOrEmpty()) {
            return Verdict(Outcome.OK, findings, cold = cold, compiles = errors?.isEmpty())
        }
        val first = errors.first()
        return Verdict(Outcome.DEGRADED, findings, "${errors.size} compiler errors, first at ${first[0]}:${first[1]} ${first[2].toString().take(160)}", cold, compiles = false)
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
                args += listOf("--analysis-mode", "full", "--jvm-target", inputs.jvmTarget)
                args += listOf("--classpath", (classpath.boot + classpath.entries).joinToString(File.pathSeparator))
                if (classpath.friends.isNotEmpty()) {
                    args += "-Xfriend-paths=${classpath.friends.joinToString(",")}"
                }
            }
            val loader = loaders.get(inputs.toolClasspath, emptyList()).loader
            val output = StringBuilder()
            val result =
                withContextLoader(loader) {
                    val runner = loader.loadClass("dev.detekt.cli.CliRunner")
                    val run = runner.getMethod("run", Array<String>::class.java, Appendable::class.java, Appendable::class.java)
                    run.invoke(runner.getDeclaredConstructor().newInstance(), args.toTypedArray(), output, output)
                }
            val container = result?.call("getContainer") ?: return@use Verdict(Outcome.FAILED, emptyList(), "${(result?.call("getError") as? Throwable)?.let(::describe)} ${output.take(300)}")
            val findings =
                (container.call("getIssues") as List<*>).filterNotNull().mapNotNull { issue ->
                    val suppressed = (issue.call("getSuppressReasons") as List<*>).isNotEmpty()
                    if (suppressed || issue.call("getSeverity").toString() != "Error") {
                        return@mapNotNull null
                    }
                    val source = issue.call("getLocation")!!.call("getSource")!!
                    Finding(id, issue.call("getRuleInstance")!!.call("getId").toString(), issue.call("getMessage").toString(), source.call("getLine") as Int, source.call("getColumn") as Int)
                }.sortedWith(FINDING_ORDER)
            val compilerErrors = COMPILER_ERRORS.find(output)?.groupValues?.get(1)?.toInt() ?: 0
            if (compilerErrors > 0) Verdict(Outcome.DEGRADED, findings, "$compilerErrors compiler errors", compiles = false) else Verdict(Outcome.OK, findings, compiles = full.takeIf { it })
        }

    private fun describe(failure: Throwable): String {
        val cause = generateSequence(failure) { it.cause }.last()
        return "$cause at ${cause.stackTrace.take(4).joinToString(" < ")}"
    }
}

private const val ERRORS_ALWAYS = "always"
private val COMPILER_ERRORS = Regex("""There were (\d+) compiler errors""")
private val FINDING_ORDER = compareBy<Finding>({ it.line }, { it.column }, { it.rule }, { it.message })
private const val BRIDGE = "com.toasttab.entangler.bridge.detekt.DetektBridge"
private const val CLI_LANE = "detekt-cli"
private const val BRIDGE_FAILURE_LIMIT = 3
private const val BRIDGE_REST_MILLIS = 300_000L
private const val LIGHT_SETUP_LIMIT = 4
