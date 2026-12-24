package com.toasttab.entangler.engine

import com.toasttab.entangler.EnginePath
import com.toasttab.entangler.workspace.LintProfile
import com.toasttab.entangler.workspace.ModuleClasspath
import org.w3c.dom.Element
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Function
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

internal class LintAnalyzer(private val host: Host) : Analyzer {
    override val id = "lint"

    private class Inputs(
        val target: Target,
        val profile: LintProfile,
        val toolClasspath: List<Path>,
        val checks: Path?,
        val baseline: Path?,
        val classpath: ModuleClasspath,
    )

    private data class Issue(val id: String, val severity: String, val message: String, val file: String, val line: Int, val column: Int)

    private class Report(val exit: Int, val issues: List<Issue>?)

    private val loaders = Loaders(1)
    private val bridgeFailures = AtomicInteger()

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val profile = worktree.profile.lint ?: return Plan.NotApplicable
        if (!profile.files.covers(target.relPath)) {
            return Plan.NotApplicable
        }
        val tool = host.toolchain.tool(worktree, profile.version) ?: return Plan.Skip("lint is not fetched yet")
        val checks = host.toolchain.built(worktree, profile.checks)
        if (profile.checks != null && checks == null) {
            return Plan.Skip("no worktree has built ${profile.checks.path}")
        }
        val classpath = host.classpath(target).getOrElse { return Plan.Skip(it.message.orEmpty()) }
        val baseline = profile.baseline?.let { worktree.root.resolve(it) }?.takeIf { it.exists() }
        val config = profile.config?.let { worktree.root.resolve(it) }
        val bridge = host.home.bridges.resolve("bridge-lint.jar").takeIf { it.exists() }
        val pooling = bridge != null && target.relPath.endsWith(".kt") && bridgeFailures.get() < BRIDGE_FAILURE_LIMIT
        val path = if (pooling) host.settings.lintPath() else EnginePath.CLI
        val toolClasspath = jars(tool) + listOfNotNull(bridge)
        val inputs = Inputs(target, profile, toolClasspath, checks, baseline, classpath)
        val fingerprint = listOf(path.name, stamp(*toolClasspath.toTypedArray()), stamp(checks, config, baseline), classpath.stamp).joinToString("#")
        return Plan.Run(fingerprint) {
            timed {
                when (path) {
                    EnginePath.CLI -> verdict(inputs, run(inputs, pooled = false))
                    EnginePath.BRIDGE -> bridgeOrCli(inputs)
                    EnginePath.VERIFY -> verify(inputs)
                }
            }
        }
    }

    private fun bridgeOrCli(inputs: Inputs): Verdict {
        val fast =
            try {
                run(inputs, pooled = true)
            } catch (failure: Throwable) {
                host.report("lint bridge failed on ${inputs.target.relPath}, using the command-line entry point: ${describe(failure)}")
                bridgeFailures.incrementAndGet()
                return verdict(inputs, run(inputs, pooled = false))
            }
        val internal = fast.issues?.filter { it.id == INTERNAL_ERROR }
        if (internal != null && internal.isEmpty()) {
            bridgeFailures.set(0)
            return verdict(inputs, fast)
        }
        val reference = run(inputs, pooled = false)
        if (reference.issues?.filter { it.id == INTERNAL_ERROR } != internal) {
            host.report("lint bridge hit an internal error on ${inputs.target.relPath} that the command-line entry point did not: ${internal?.firstOrNull()?.message?.take(300)}")
            bridgeFailures.incrementAndGet()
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
        return Verdict(verdict.outcome, verdict.findings, listOfNotNull(verdict.note, difference?.let { "MISMATCH ${it.take(600)}" } ?: "verified").joinToString("; "))
    }

    private fun verdict(inputs: Inputs, report: Report): Verdict {
        val issues = report.issues ?: return Verdict(Outcome.FAILED, emptyList(), "lint exit ${report.exit} without a report")
        val findings =
            issues.filter { it.id !in inputs.profile.ignoredIssues && (it.severity == "Error" || it.severity == "Fatal") && it.file.endsWith(inputs.target.relPath) }
                .map { Finding(id, it.id, it.message, it.line, it.column) }
        return Verdict(Outcome.OK, findings)
    }

    private fun run(inputs: Inputs, pooled: Boolean): Report =
        host.shadows.create(inputs.target).use { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val root = target.worktree.root
            val config = inputs.profile.config?.let { host.shadows.mirror(shadow, root, it) }
            var directory = target.relPath.substringBeforeLast('/', "")
            while (directory.isNotEmpty()) {
                host.shadows.mirror(shadow, root, "$directory/lint.xml")
                directory = directory.substringBeforeLast('/', "")
            }
            val report = shadow.root.resolve("lint-report.xml")
            val descriptor = shadow.root.resolve("lint-project.xml")
            val manifest =
                classpath.manifest?.let { facts ->
                    shadow.root.resolve("${classpath.module}/AndroidManifest.xml").also {
                        it.writeText(
                            "<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\" package=\"${escape(facts.packageName)}\">" +
                                "<uses-sdk android:minSdkVersion=\"${escape(facts.minSdk)}\" android:targetSdkVersion=\"${escape(facts.targetSdk)}\"/></manifest>\n"
                        )
                    }
                }
            descriptor.writeText(descriptor(shadow, target, classpath, inputs.checks, manifest))
            val cache = host.home.cache.resolve("lint").createDirectories()
            val args = arrayListOf("--project", descriptor.toString(), "--xml", report.toString(), "--quiet", "--offline", "--nolines", "--exitcode", "--fullpath")
            args += listOf("--cache-dir", cache.toString())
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
            val hosted = loaders.get(inputs.toolClasspath)
            val exit =
                withContextLoader(hosted.loader) {
                    if (pooled) {
                        val request =
                            mapOf(
                                "args" to args,
                                "environment" to environment(classpath),
                                "limit" to host.settings.sessionLimit,
                                "empty" to host.home.scratch.resolve("empty").createDirectories().toString(),
                                "path" to shadow.file.toString(),
                                "content" to target.content,
                            )
                        val reply = hosted.part<Function<Map<String, Any?>, Map<String, Any?>>>("bridge", BRIDGE).apply(request)
                        check(reply["served"] == true) { "lint did not analyze the in-memory content" }
                        reply["exit"] as Int
                    } else {
                        val main = hosted.loader.loadClass("com.android.tools.lint.Main")
                        main.getMethod("run", Array<String>::class.java).invoke(main.getDeclaredConstructor().newInstance(), args.toTypedArray()) as Int
                    }
                }
            Report(exit, if (report.exists()) issues(report, shadow) else null)
        }

    private fun issues(report: Path, shadow: Shadow): List<Issue> {
        val prefix = "${shadow.root}/"
        val elements = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(report.toFile()).documentElement.getElementsByTagName("issue")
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

    private fun environment(classpath: ModuleClasspath): String =
        sha256(listOf(classpath.stamp, classpath.module, classpath.test, classpath.android, classpath.compileTarget, classpath.boot, classpath.entries).joinToString("|"))

    private fun descriptor(shadow: Shadow, target: Target, classpath: ModuleClasspath, checks: Path?, manifest: Path?): String =
        buildString {
            append("<project incomplete=\"true\">\n")
            append("<root dir=\"${escape(shadow.root.toString())}\"/>\n")
            classpath.boot.firstOrNull { it.fileName.toString() == "android.jar" }?.parent?.parent?.parent?.let { append("<sdk dir=\"${escape(it.toString())}\"/>\n") }
            append("<module name=\"${escape(classpath.module)}\" android=\"${classpath.android}\" library=\"true\" compute_source_roots=\"false\"")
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
            if (checks != null) {
                append("<lint-checks jar=\"${escape(checks.toString())}\"/>\n")
            }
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
private const val INTERNAL_ERROR = "LintError"
private const val BRIDGE_FAILURE_LIMIT = 3
