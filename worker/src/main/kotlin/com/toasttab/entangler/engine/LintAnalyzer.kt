package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.Bridge
import com.toasttab.entangler.bridge.Reply
import com.toasttab.entangler.bridge.Request
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.lintVersion
import org.w3c.dom.Element
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists

internal class LintAnalyzer(
    private val host: Host
) : Analyzer {
    override val id = "lint"

    private class Inputs(
        val target: Target,
        val config: String?,
        val toolClasspath: List<Path>,
        val toolStamp: String,
        val checks: List<Path>,
        val baseline: Path?,
        val classpath: ModuleClasspath,
        val lane: String,
    )

    private data class Issue(
        val id: String,
        val severity: String,
        val message: String,
        val file: String,
        val line: Int,
        val column: Int
    )

    private class Report(
        val exit: Int,
        val issues: List<Issue>?,
        val cold: Boolean
    )

    private val loaders = Loaders(LOADER_LIMIT)
    private val breaker = Breaker(BRIDGE_FAILURE_LIMIT, BRIDGE_REST_MILLIS)
    private val lintCache = host.home.cache.resolve("lint").createDirectories()
    private val emptyDirectory = host.home.scratch.resolve("empty").createDirectories()

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        if (SOURCES.none(target.relPath::endsWith)) {
            return Plan.NotApplicable
        }
        val wiring = host.wirings.of(worktree)
        val lint = wiring.owner(target.relPath)?.lint ?: return Plan.NotApplicable
        val version =
            lint.version ?: lint.agp?.let { lintVersion(wiring.version(Tool.ANDROID_LINT, it)) }
                ?: return Plan.Skip("tool", "the build does not say which lint it runs")
        val tool = host.toolchain.tool(Tool.ANDROID_LINT, version) ?: return Plan.Skip("tool", "lint is not fetched yet")
        val checks =
            lint.checks.map { check ->
                if (!check.endsWith(".jar")) {
                    return Plan.Skip("rules", "lint check $check is not one this tool fetches")
                }
                host.toolchain.built(worktree, check) ?: return Plan.Skip("rules", "no worktree has built $check")
            }
        val classpath = host.classpath(target) { return it }
        val baseline = lint.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val config = lint.config?.let { worktree.root.resolve(it) }
        val bridge = host.home.bridges.resolve("bridge-lint.jar").takeIf(disk::exists)
        val pooling = bridge != null && target.relPath.endsWith(".kt") && breaker.allows()
        val path =
            when {
                !pooling -> EnginePath.CLI
                target.verify -> EnginePath.VERIFY
                else -> EnginePath.BRIDGE
            }
        val toolClasspath = disk.jars(tool) + listOfNotNull(bridge)
        val toolStamp = disk.stamp(listOf(tool, bridge))
        val lane = if (path == EnginePath.CLI) CLI_LANE else "lint:${classpath.identity}"
        val inputs = Inputs(target, lint.config, toolClasspath, toolStamp, checks, baseline, classpath, lane)
        val settings = checks + listOf(config, baseline) + directoryConfigs(target).map { worktree.root.resolve(it) }
        val fingerprint = listOf(path.name, toolStamp, disk.identity(settings), classpath.identity).joinToString("#")
        return Plan.Run(fingerprint, lane, "$id:${classpath.origin}".takeIf { path == EnginePath.BRIDGE }) {
            timed {
                when (path) {
                    EnginePath.CLI -> verdict(inputs, run(inputs, pooled = false))
                    EnginePath.BRIDGE -> bridgeOrCli(inputs)
                    EnginePath.VERIFY -> verify(inputs)
                }
            }
        }
    }

    override fun trim(idleMillis: Long, keep: Int) {
        command(mapOf("command" to "trim", "idleMillis" to idleMillis, "keep" to keep))
    }

    override fun kept(): String =
        "${command(mapOf("command" to "count")).sumOf { it["count"] as Int }} sessions"

    private fun command(request: Request): List<Reply> =
        loaders.all().map { hosted ->
            withContextLoader(hosted.loader) { hosted.part<Bridge>("bridge", BRIDGE).apply(request) }
        }

    private fun directoryConfigs(target: Target): List<String> =
        generateSequence(target.relPath.substringBeforeLast('/', "")) {
            it.substringBeforeLast('/', "")
        }.takeWhile { it.isNotEmpty() }.map { "$it/lint.xml" }.toList()

    private fun bridgeOrCli(inputs: Inputs): Verdict {
        val fast =
            try {
                run(inputs, pooled = true)
            } catch (failure: Throwable) {
                host.report("lint bridge failed on ${inputs.target.relPath}, using the command-line entry point: ${describe(failure)}")
                breaker.failed()
                return verdict(inputs, run(inputs, pooled = false))
            }
        val internal = fast.issues?.filter { it.id == INTERNAL_ERROR }
        if (internal != null && internal.isEmpty()) {
            breaker.succeeded()
            return verdict(inputs, fast)
        }
        val reference = run(inputs, pooled = false)
        if (reference.issues?.filter { it.id == INTERNAL_ERROR } != internal) {
            val message = internal?.firstOrNull()?.message?.take(300)
            host.report("lint bridge hit an internal error on ${inputs.target.relPath} that the command-line entry point did not: $message")
            breaker.failed()
        }
        return verdict(inputs, reference)
    }

    private fun verify(inputs: Inputs): Verdict {
        val reference = run(inputs, pooled = false)
        val difference =
            try {
                val fast = run(inputs, pooled = true)
                val expected = reference.issues.orEmpty()
                val actual = fast.issues.orEmpty()
                when {
                    fast.exit != reference.exit -> "exit ${fast.exit}, reference ${reference.exit}"
                    (fast.issues == null) != (reference.issues == null) -> "report ${fast.issues != null}, reference ${reference.issues != null}"
                    actual != expected -> "only bridge ${actual - expected.toSet()}, only reference ${expected - actual.toSet()}"
                    else -> null
                }
            } catch (failure: Throwable) {
                "bridge failed: ${describe(failure)}"
            }
        if (difference != null) {
            host.report("lint verify mismatch on ${inputs.target.relPath}: $difference")
        }
        val verdict = verdict(inputs, reference)
        return Verdict(
            verdict.outcome,
            verdict.findings,
            listOfNotNull(
                verdict.note,
                difference?.let { "MISMATCH ${it.take(600)}" } ?: "verified"
            ).joinToString("; ")
        )
    }

    private fun verdict(inputs: Inputs, report: Report): Verdict {
        val issues = report.issues ?: return Verdict(Outcome.FAILED, emptyList(), "lint exit ${report.exit} without a report")
        val findings =
            issues.filter {
                it.id !in ABOUT_THE_RUN && (it.severity == "Error" || it.severity == "Fatal") &&
                    it.file.endsWith(inputs.target.relPath)
            }
                .map { Finding(id, it.id, it.message, it.line, it.column) }
        return Verdict(Outcome.OK, findings, cold = report.cold)
    }

    /**
     * Run the bridge only in the lane the plan named. Jobs in that lane share the same tree and compiler environment.
     */
    private fun run(inputs: Inputs, pooled: Boolean): Report =
        (if (pooled) host.shadows.kept(inputs.lane, inputs.target) else host.shadows.create(inputs.target)).use { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val root = target.worktree.root
            val config = inputs.config?.let { shadow.mirror(root.resolve(it), it) }
            directoryConfigs(target).forEach { shadow.mirror(root.resolve(it), it) }
            val report = shadow.root.resolve("lint-report.xml")
            val manifest =
                classpath.manifest?.let { facts ->
                    shadow.write(
                        "${classpath.module}/AndroidManifest.xml",
                        "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"${escape(facts.packageName)}\">" +
                            "<uses-sdk android:minSdkVersion=\"${escape(
                                facts.minSdk
                            )}\" android:targetSdkVersion=\"${escape(facts.targetSdk)}\"/></manifest>\n",
                    )
                }
            val descriptor = shadow.write("lint-project.xml", descriptor(shadow, target, classpath, inputs.checks, manifest))
            val cache = lintCache
            val args = mutableListOf("--project", descriptor.toString(), "--xml", report.toString())
            args += listOf("--quiet", "--offline", "--nolines", "--exitcode", "--fullpath", "--cache-dir", cache.toString())
            if (config != null) {
                args += listOf("--config", config.toString())
            }
            if (inputs.baseline != null) {
                args += listOf("--baseline", host.baselines.lint(inputs.baseline, target.relPath).toString())
            }
            val options = classpath.lint
            val disabled = options.disabled + options.severities.filterValues { it == "IGNORE" }.keys
            if (disabled.isNotEmpty()) {
                args += listOf("--disable", disabled.distinct().joinToString(","))
            }
            for ((flag, severity) in SEVERITY_FLAGS) {
                val ids = options.severities.filterValues { it == severity }.keys
                if (ids.isNotEmpty()) {
                    args += listOf(flag, ids.joinToString(","))
                }
            }
            if (options.warningsAsErrors) {
                args += "-Werror"
            }
            val hosted = loaders.get(inputs.toolStamp, inputs.toolClasspath)
            var cold = false
            val exit =
                withContextLoader(hosted.loader) {
                    if (pooled) {
                        val request =
                            mapOf(
                                "args" to args,
                                "environment" to classpath.identity,
                                "limit" to host.settings.sessionLimit,
                                "empty" to emptyDirectory.toString(),
                                "path" to shadow.file.toString(),
                                "content" to target.content,
                            )
                        val reply = hosted.part<Bridge>("bridge", BRIDGE).apply(request)
                        check(reply["served"] == true) { "lint did not analyze the in-memory content" }
                        cold = reply["reused"] == false
                        reply["exit"] as Int
                    } else {
                        val main = hosted.loader.loadClass("com.android.tools.lint.Main")
                        main.getMethod(
                            "run",
                            Array<String>::class.java
                        ).invoke(main.getDeclaredConstructor().newInstance(), args.toTypedArray()) as Int
                    }
                }
            val issues = if (report.exists()) issues(report, shadow) else null
            report.deleteIfExists()
            Report(exit, issues, cold)
        }

    private fun issues(report: Path, shadow: Shadow): List<Issue> {
        val prefix = "${shadow.root}/"
        val elements = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(
            report.toFile()
        ).documentElement.getElementsByTagName("issue")
        return (0 until elements.length).map { elements.item(it) as Element }.map { issue ->
            val location = issue.getElementsByTagName("location").item(0) as? Element
            Issue(
                id = issue.getAttribute("id"),
                severity = issue.getAttribute("severity"),
                message = issue.getAttribute("message"),
                file = location?.getAttribute("file").orEmpty().removePrefix(prefix),
                line = location?.getAttribute("line")?.toIntOrNull() ?: 0,
                column = location?.getAttribute("column")?.toIntOrNull() ?: 0,
            )
        }
    }

    private fun descriptor(shadow: Shadow, target: Target, classpath: ModuleClasspath, checks: List<Path>, manifest: Path?): String =
        buildString {
            append("<project incomplete=\"true\">\n")
            append("<root dir=\"${escape(shadow.root.toString())}\"/>\n")
            classpath.boot.firstOrNull {
                it.fileName.toString() == "android.jar"
            }?.parent?.parent?.parent?.let { append("<sdk dir=\"${escape(it.toString())}\"/>\n") }
            append(
                "<module name=\"${escape(classpath.module)}\" android=\"${classpath.android}\" library=\"true\" compute_source_roots=\"false\""
            )
            if (classpath.compileTarget.isNotEmpty()) {
                append(" compile-sdk-version=\"${escape(classpath.compileTarget)}\"")
            }
            append(">\n<src file=\"${escape(shadow.file.toString())}\"")
            if (classpath.test) {
                append(" test=\"true\"")
            }
            append("/>\n")
            if (manifest != null) {
                append("<manifest file=\"${escape(manifest.toString())}\"/>\n")
            }
            classpath.manifest?.merged?.let { append("<merged-manifest file=\"${escape(it.toString())}\"/>\n") }
            classpath.entries.forEach { append("<classpath jar=\"${escape(it.toString())}\"/>\n") }
            checks.forEach { append("<lint-checks jar=\"${escape(it.toString())}\"/>\n") }
            append("</module>\n</project>\n")
        }

    private fun describe(failure: Throwable): String {
        val cause = generateSequence(failure) { it.cause }.last()
        return "$cause at ${cause.stackTrace.take(6).joinToString(" < ")}"
    }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
}

private val SEVERITY_FLAGS = listOf("--fatal" to "FATAL", "--error" to "ERROR", "--warning" to "WARNING", "--info" to "INFORMATIONAL")
private const val BRIDGE = "com.toasttab.entangler.bridge.lint.LintBridge"
private const val CLI_LANE = "lint-cli"
private const val INTERNAL_ERROR = "LintError"
private val SOURCES = listOf(".kt", ".java")

private val ABOUT_THE_RUN = setOf("LintBaseline", "LintBaselineFixed", INTERNAL_ERROR, "ObsoleteLintCustomCheck")
private const val BRIDGE_FAILURE_LIMIT = 3
private const val BRIDGE_REST_MILLIS = 300_000L
private const val LOADER_LIMIT = 2
