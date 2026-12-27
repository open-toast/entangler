package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.LintProtocol
import com.toasttab.entangler.bridge.protocol.LintRequest
import com.toasttab.entangler.parseXml
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.Tool
import org.w3c.dom.Element
import java.nio.file.Path
import java.time.Duration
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
    )

    private class Issue(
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

    private val loaders = Loaders(LintProtocol::class.java, "com.toasttab.entangler.bridge.lint.LintBridge")
    private val lintCache = host.home.cache.resolve("lint").createDirectories()
    private val emptyDirectory = host.home.scratch.resolve("empty").createDirectories()

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        if (!target.relPath.endsWith(".kt")) {
            return Plan.NotApplicable
        }
        val wiring = host.wirings.of(worktree)
        val lint = wiring.owner(target.relPath)?.lint ?: return Plan.NotApplicable
        val version = wiring.lintVersion(lint) ?: return Plan.Skip("tool", "the build does not say which lint it runs")
        val tool = host.toolchain.tool(Tool.ANDROID_LINT, version) ?: return Plan.Skip("tool", "lint is not fetched yet")
        val checks =
            lint.checks.map { check ->
                if (!check.endsWith(".jar")) {
                    return Plan.Skip("rules", "lint check $check is not one this tool fetches")
                }
                host.toolchain.built(worktree, check) ?: return Plan.Skip("rules", "no worktree has built $check")
            }
        val classpath = host.classpath(target) { return it }
        if (!classpath.modeled) {
            return Plan.Skip("classpath", "the build writes no lint model for ${target.relPath.substringBeforeLast('/')}")
        }
        val baseline = lint.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val config = lint.config?.let { worktree.root.resolve(it) }
        val bridge = host.home.bridges.resolve("bridge-lint.jar")
        val toolClasspath = disk.jars(tool) + listOf(bridge)
        val toolStamp = disk.stamp(listOf(tool, bridge))
        val loaded = checks + classpath.checks
        val inputs = Inputs(target, lint.config, toolClasspath, toolStamp, loaded, baseline, classpath)
        val settings = loaded + listOf(config, baseline) + directoryConfigs(target).map { worktree.root.resolve(it) }
        val fingerprint = listOf(toolStamp, disk.identity(settings), classpath.identity).joinToString("#")
        return Plan.Run(fingerprint, "$id:${classpath.identity}", "$id:${classpath.origin}") { analyze(inputs) }
    }

    override fun trim(idle: Duration) {
        loaders.askCreated { it.trim(idle) }
        host.shadows.trim()
    }

    override fun kept(): String =
        "${loaders.askCreated { it.count() }.sum()} sessions"

    private fun directoryConfigs(target: Target): List<String> =
        generateSequence(target.relPath.substringBeforeLast('/', "")) {
            it.substringBeforeLast('/', "")
        }.takeWhile { it.isNotEmpty() }.map { "$it/lint.xml" }.toList()

    private fun analyze(inputs: Inputs): Verdict {
        val report = run(inputs)
        val issues = report.issues ?: return Verdict(Outcome.FAILED, emptyList(), "lint exit ${report.exit} without a report")
        issues.firstOrNull { it.id == INTERNAL_ERROR }?.let { return Verdict(Outcome.FAILED, emptyList(), it.message.take(300), report.cold) }
        val findings =
            issues.filter {
                it.id !in ABOUT_THE_RUN && (it.severity == "Error" || it.severity == "Fatal") &&
                    it.file.endsWith(inputs.target.relPath) && it.line > 0
            }
                .map { Finding(id, it.id, it.message, it.line, it.column) }
        return Verdict(Outcome.OK, findings, cold = report.cold)
    }

    private fun run(inputs: Inputs): Report =
        host.shadows.kept(inputs.classpath.identity, inputs.target.relPath, inputs.target.content) { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val root = target.worktree.root
            val config = inputs.config?.let { shadow.mirror(root.resolve(it), it) }
            directoryConfigs(target).forEach { shadow.mirror(root.resolve(it), it) }
            val report = shadow.root.resolve("lint-report.xml")
            report.deleteIfExists()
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
            val args = mutableListOf("--project", descriptor.toString(), "--xml", report.toString())
            args += listOf("--quiet", "--offline", "--nolines", "--exitcode", "--fullpath", "--cache-dir", lintCache.toString())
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
            val request =
                LintRequest(
                    args = args,
                    environment = classpath.identity,
                    limit = host.settings.sessionLimit,
                    empty = emptyDirectory.toString(),
                    path = shadow.file.toString(),
                    content = target.content,
                    checkTestSources = options.checkTestSources,
                )
            val reply = loaders.ask(inputs.toolStamp, inputs.toolClasspath) { it.analyze(request) }
            check(reply.served) { "lint did not analyze the in-memory content" }
            Report(reply.exit, if (report.exists()) issues(report, shadow) else null, !reply.reused)
        }

    private fun issues(report: Path, shadow: Shadow): List<Issue> {
        val prefix = "${shadow.root}/"
        val elements = parseXml(report).getElementsByTagName("issue")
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

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
}

private val SEVERITY_FLAGS = listOf("--fatal" to "FATAL", "--error" to "ERROR", "--warning" to "WARNING", "--info" to "INFORMATIONAL")
private const val INTERNAL_ERROR = "LintError"

private val ABOUT_THE_RUN = setOf("LintBaseline", "LintBaselineFixed", "ObsoleteLintCustomCheck")
