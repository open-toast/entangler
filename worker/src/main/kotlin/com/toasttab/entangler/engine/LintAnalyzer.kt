package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.LintProtocol
import com.toasttab.entangler.bridge.protocol.LintRequest
import com.toasttab.entangler.parseXml
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.PROJECT_SCRIPTS
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.isValues
import org.w3c.dom.Element
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries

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
        val kind: Kind,
        val beside: List<String>,
    )

    private enum class Kind {
        KOTLIN,
        SCRIPT,
        VALUES,
    }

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
        val kind =
            when {
                target.relPath.endsWith(".kt") -> Kind.KOTLIN
                target.relPath.substringAfterLast('/') in PROJECT_SCRIPTS -> Kind.SCRIPT
                isValues(target.relPath) -> Kind.VALUES
                else -> return Plan.NotApplicable
            }
        val wiring = host.wirings.of(worktree)
        val owner = wiring.owner(target.relPath) ?: return Plan.NotApplicable
        if (kind == Kind.SCRIPT && owner.dir != target.relPath.substringBeforeLast('/', "")) {
            return Plan.NotApplicable
        }
        val lint = owner.lint ?: return Plan.NotApplicable
        val version = wiring.lintVersion(lint) ?: return Plan.Skip("tool", "the build does not say which lint it runs")
        val tool = host.toolchain.tool(Tool.ANDROID_LINT, version) ?: return Plan.Skip("tool", "lint is not fetched yet")
        val checks =
            lint.checks.map { check ->
                if (!check.endsWith(".jar")) {
                    return Plan.Skip("rules", "lint check $check is not one this tool fetches")
                }
                host.toolchain.built(worktree, check) ?: return Plan.Skip("rules", "no worktree has built $check")
            }
        val groovy = lint.groovy.map(Path::of).filter(disk::exists)
        val classpaths =
            if (kind == Kind.KOTLIN) host.classpaths(target) { return it } else listOf(uncompiled(target, owner.dir, groovy) { return it })
        val baseline = lint.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val config = lint.config?.let { worktree.root.resolve(it) }
        val bridge = host.home.bridges.resolve("bridge-lint.jar")
        val toolClasspath = disk.jars(tool) + groovy + listOf(bridge)
        val toolStamp = disk.stamp(listOf(tool, bridge) + groovy)
        val beside = if (kind == Kind.VALUES) translations(worktree.root, target.relPath) else emptyList()
        val catalog = worktree.root.resolve(CATALOG).takeIf { kind == Kind.SCRIPT }
        val runs =
            classpaths.map { classpath ->
                val loaded = checks + classpath.checks
                val inputs = Inputs(target, lint.config, toolClasspath, toolStamp, loaded, baseline, classpath, kind, beside)
                val settings =
                    loaded + listOf(config, baseline, catalog) + (directoryConfigs(target) + beside).map { worktree.root.resolve(it) }
                inputs to listOf(toolStamp, disk.identity(settings), environment(inputs)).joinToString("#")
            }
        val first = runs.first().first
        return Plan.Run(runs.joinToString("+") { it.second }, "$id:${environment(first)}", "$id:${first.classpath.origin}") {
            together(runs.map { analyze(it.first) })
        }
    }

    private fun together(verdicts: List<Verdict>): Verdict =
        verdicts.firstOrNull { it.outcome != Outcome.OK }
            ?: Verdict(Outcome.OK, verdicts.flatMap { it.findings }.distinct(), cold = verdicts.any { it.cold })

    private inline fun uncompiled(target: Target, module: String, groovy: List<Path>, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
        if (module.isEmpty()) {
            otherwise(Plan.Skip("module", "the files of the root project are not ones lint is run on here"))
        }
        if (target.relPath.endsWith(GROOVY_SCRIPT) && groovy.isEmpty()) {
            otherwise(Plan.Skip("tool", "which Groovy the build runs on is not known until the build is synced again"))
        }
        return host.models.find(target.worktree, module, MAIN_SOURCES)
            ?: otherwise(Plan.Skip("classpath", "no worktree has built a lint model for $module"))
    }

    private fun translations(root: Path, relPath: String): List<String> {
        val directory = relPath.substringBeforeLast('/')
        val resources = directory.substringBeforeLast('/')
        val name = relPath.substringAfterLast('/')
        return runCatching { root.resolve(resources).listDirectoryEntries("$VALUES*") }.getOrDefault(emptyList())
            .map { "$resources/${it.fileName}/$name" }
            .filter { it != relPath && host.disk.exists(root.resolve(it)) }
            .sorted()
    }

    private fun environment(inputs: Inputs): String =
        if (inputs.kind == Kind.KOTLIN) inputs.classpath.identity else "${inputs.classpath.identity}:${inputs.kind}"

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
        host.shadows.kept(environment(inputs), inputs.target.relPath, inputs.target.content) { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val root = target.worktree.root
            val config = inputs.config?.let { shadow.mirror(root.resolve(it), it) }
            directoryConfigs(target).forEach { shadow.mirror(root.resolve(it), it) }
            if (inputs.kind == Kind.SCRIPT) {
                shadow.mirror(root.resolve(CATALOG), CATALOG)
            }
            val beside = inputs.beside.mapNotNull { shadow.mirror(root.resolve(it), it) }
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
            val descriptor = shadow.write("lint-project.xml", descriptor(shadow, inputs, manifest, beside))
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
                    environment = environment(inputs),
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

    private fun descriptor(shadow: Shadow, inputs: Inputs, manifest: Path?, beside: List<Path>): String =
        buildString {
            val classpath = inputs.classpath
            val compiled = inputs.kind == Kind.KOTLIN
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
            if (inputs.kind == Kind.VALUES) {
                (listOf(shadow.file) + beside).forEach { append(">\n<resource file=\"${escape(it.toString())}\"/") }
                append(">\n")
            } else {
                append(">\n<src file=\"${escape(shadow.file.toString())}\"")
                if (classpath.test && compiled) {
                    append(" test=\"true\"")
                }
                append("/>\n")
            }
            if (manifest != null) {
                append("<manifest file=\"${escape(manifest.toString())}\"/>\n")
            }
            classpath.manifest?.merged?.let { append("<merged-manifest file=\"${escape(it.toString())}\"/>\n") }
            if (compiled) {
                classpath.entries.forEach { append("<classpath jar=\"${escape(it.toString())}\"/>\n") }
            }
            inputs.checks.forEach { append("<lint-checks jar=\"${escape(it.toString())}\"/>\n") }
            append("</module>\n</project>\n")
        }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
}

private val SEVERITY_FLAGS = listOf("--fatal" to "FATAL", "--error" to "ERROR", "--warning" to "WARNING", "--info" to "INFORMATIONAL")
private const val INTERNAL_ERROR = "LintError"
private const val GROOVY_SCRIPT = ".gradle"
private const val MAIN_SOURCES = "src/main"
private const val CATALOG = "gradle/libs.versions.toml"
private const val VALUES = "values"

private val ABOUT_THE_RUN = setOf("LintBaseline", "LintBaselineFixed", "ObsoleteLintCustomCheck")
