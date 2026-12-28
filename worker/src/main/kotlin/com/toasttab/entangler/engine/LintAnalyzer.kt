package com.toasttab.entangler.engine

import com.toasttab.entangler.FRESH
import com.toasttab.entangler.Fresh
import com.toasttab.entangler.bridge.protocol.LintProtocol
import com.toasttab.entangler.bridge.protocol.LintRequest
import com.toasttab.entangler.bridge.protocol.LintSource
import com.toasttab.entangler.descendants
import com.toasttab.entangler.parseXml
import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.CATALOG
import com.toasttab.entangler.workspace.KOTLIN
import com.toasttab.entangler.workspace.LINT
import com.toasttab.entangler.workspace.MAIN_SOURCES
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.PROJECT_SCRIPTS
import com.toasttab.entangler.workspace.SourceKind
import com.toasttab.entangler.workspace.isResource
import com.toasttab.entangler.workspace.readSource
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

internal class LintAnalyzer(
    private val host: Host
) : Analyzer {
    override val id = LINT

    private class Inputs(
        val target: Target,
        val config: String?,
        val toolClasspath: List<Path>,
        val toolStamp: String,
        val checks: List<Path>,
        val baseline: Path?,
        val classpath: ModuleClasspath,
        val kind: Kind,
        val around: List<String>,
        val beside: List<String>,
        val manifest: LintManifest?,
        val named: List<LintSource>,
        val resources: String,
    )

    private enum class Kind {
        KOTLIN,
        SCRIPT,
        RESOURCE,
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
        val cold: Boolean,
        val mergedManifest: Boolean,
        val gathered: Set<String>,
        val leftOut: List<String>
    )

    private val loaders = Loaders(LintProtocol::class.java, "com.toasttab.entangler.bridge.lint.LintBridge")
    private val lintCache = host.home.cache.resolve("lint").createDirectories()
    private val emptyDirectory = host.home.scratch.resolve("empty").createDirectories()
    private val mergedFrom = ConcurrentHashMap<Path, String>()
    private val heldResources = Fresh<List<Path>, String>(FRESH)

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        val kind =
            when {
                target.relPath.endsWith(KOTLIN) -> Kind.KOTLIN
                target.relPath.substringAfterLast('/') in PROJECT_SCRIPTS -> Kind.SCRIPT
                isResource(target.relPath) -> Kind.RESOURCE
                else -> return Plan.NotApplicable
            }
        val wiring = host.wirings.of(worktree)
        val owner = wiring.owner(target.relPath) ?: return Plan.NotApplicable
        if (kind == Kind.SCRIPT && owner.dir != target.relPath.substringBeforeLast('/', "")) {
            return Plan.NotApplicable
        }
        val lint = owner.lint ?: return Plan.NotApplicable
        if (lint.classpath.isEmpty()) {
            return Plan.Skip("tool", lint.unable?.let { "Gradle could not resolve lint's jars: $it" } ?: UNREPORTED)
        }
        val tool = host.jars(worktree, lint.classpath)
        tool.missing?.let { return Plan.Skip("tool", "$it is gone, a jar of lint: sync again") }
        val checks =
            lint.checks.map { check ->
                if (!check.endsWith(".jar")) {
                    return Plan.Skip("rules", "lint check $check is not one this tool fetches")
                }
                host.toolchain.built(worktree, check) ?: return Plan.Skip("rules", "no worktree has built $check")
            }
        val groovy = lint.groovy.map(Path::of).filter(disk::exists)
        val classpaths =
            if (kind == Kind.KOTLIN) {
                host.classpaths(target) { return it }.filter(::checked).ifEmpty { return Plan.NotApplicable }
            } else {
                listOf(uncompiled(target, owner.dir, groovy) { return it })
            }
        val baseline = lint.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val config = lint.config?.let { worktree.root.resolve(it) }
        val bridge = host.home.bridges.resolve("bridge-lint.jar")
        val toolClasspath = tool.files + groovy + listOf(bridge)
        val toolStamp = sha256("${tool.stamp}|${disk.stamp(listOf(bridge) + groovy)}")
        val beside = if (kind == Kind.RESOURCE) resourcesBeside(worktree.root, target.relPath) else emptyList()
        val around = directoryConfigs(target) + listOfNotNull(CATALOG.takeIf { kind == Kind.SCRIPT })
        val runs =
            classpaths.map { classpath ->
                val loaded = checks + classpath.checks
                val manifest = lintManifest(worktree.root, classpath, disk, mergedFrom)
                val named = if (kind == Kind.KOTLIN) named(target, classpath) else emptyList()
                val resources = if (kind == Kind.KOTLIN) held(classpath.facts.resources) else ""
                val inputs =
                    Inputs(
                        target,
                        lint.config,
                        toolClasspath,
                        toolStamp,
                        loaded,
                        baseline,
                        classpath,
                        kind,
                        around,
                        beside,
                        manifest,
                        named,
                        resources,
                    )
                val settings =
                    loaded + listOf(config, baseline) + (around + beside).map { worktree.root.resolve(it) } + manifest?.reads.orEmpty()
                val read = sha256(named.joinToString("|") { "${it.path}:${sha256(it.content)}" })
                val parts = listOf(toolStamp, disk.identity(settings), manifest?.unsure.orEmpty(), environment(inputs), read, resources)
                inputs to parts.joinToString("#")
            }
        val first = runs.first().first
        val kept = Plan.Session("$id:${environment(first)}", "$id:${first.classpath.origin}", runs.map { environment(it.first) })
        return Plan.Run(runs.joinToString("+") { it.second }, kept) { together(runs.map { analyze(it.first) }) }
    }

    private fun named(target: Target, classpath: ModuleClasspath): List<LintSource> =
        named(target.worktree.root.resolve(target.relPath), target.content, classpath.sources) { host.disk.names(it, ::topLevelNames) }
            .take(MAX_NAMED_SOURCES)
            .mapNotNull { file -> readSource(file)?.let { LintSource(file.toString(), it) } }

    private fun checked(classpath: ModuleClasspath): Boolean =
        when {
            classpath.facts.kind == SourceKind.TEST_FIXTURES -> !classpath.lint.ignoreTestFixtures
            classpath.facts.kind.tests -> !classpath.lint.ignoreTestSources
            else -> true
        }

    private fun held(directories: List<Path>): String =
        heldResources.get(directories) { roots ->
            val files =
                roots.flatMapIndexed { index, root ->
                    entries(root).flatMap { type -> entries(type).map { "$index/${type.name}/${it.name}" to it } }
                }.sortedBy { it.first }
            val contents = host.disk.identity(files.map { (_, file) -> file.takeIf { it.name.endsWith(XML) } })
            sha256(files.joinToString("|") { it.first } + "#" + contents)
        }

    private fun together(verdicts: List<Verdict>): Verdict =
        verdicts.firstOrNull { it.outcome != Outcome.OK }
            ?: Verdict(
                outcome = Outcome.OK,
                findings = verdicts.flatMap { it.findings }.distinct(),
                note = verdicts.firstNotNullOfOrNull { it.note },
                cold = verdicts.any { it.cold },
            )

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

    private fun environment(inputs: Inputs): String =
        if (inputs.kind == Kind.SCRIPT) "${inputs.classpath.identity}:${inputs.kind}" else inputs.classpath.identity

    override fun trim(idle: Duration) {
        loaders.askCreated { it.trim(idle) }
        host.shadows.trim()
    }

    override fun release(environments: Collection<String>): Int {
        val closed = loaders.askCreated { it.release(environments.toList()) }.sum()
        environments.forEach(host.shadows::release)
        return closed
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
        issues.firstOrNull { it.id == INTERNAL_ERROR }?.let {
            return Verdict(Outcome.FAILED, emptyList(), it.message.take(NOTE_LENGTH), report.cold)
        }
        val unsure = inputs.manifest?.unsure
        if (report.mergedManifest && unsure != null) {
            return Verdict(Outcome.DEGRADED, emptyList(), "a check reads the merged manifest, and $unsure", report.cold)
        }
        val findings =
            issues.filter {
                it.id !in ABOUT_THE_RUN && it.id !in report.gathered && (it.severity == "Error" || it.severity == "Fatal") &&
                    it.file.endsWith(inputs.target.relPath) && it.line > 0 && !beyond(inputs, it)
            }
                .map { Finding(id, it.id, it.message, it.line, it.column) }
        val note = report.leftOut.takeIf { it.isNotEmpty() }?.let { "$LEFT_OUT ${it.joinToString(", ")}" }
        return Verdict(Outcome.OK, findings, note, report.cold)
    }

    private fun beyond(inputs: Inputs, issue: Issue): Boolean {
        if (inputs.kind != Kind.RESOURCE) {
            return false
        }
        val module = inputs.target.worktree.root.resolve(inputs.classpath.module)
        return issue.id == MISSING_CLASS && declaredInSources(module, issue.message, host.disk::exists)
    }

    private fun run(inputs: Inputs): Report =
        host.shadows.kept(environment(inputs), inputs.target.relPath, inputs.target.content) { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val root = target.worktree.root
            val config = inputs.config?.let { shadow.mirror(root.resolve(it), it) }
            inputs.around.forEach { shadow.mirror(root.resolve(it), it) }
            val beside = inputs.beside.mapNotNull { shadow.mirror(root.resolve(it), it) }
            if (inputs.kind == Kind.RESOURCE) {
                resourceRoots(target.relPath).forEach { shadow.keep(it, inputs.beside) }
            }
            val report = shadow.root.resolve("lint-report.xml")
            report.deleteIfExists()
            val manifest = inputs.manifest?.let { shadow.write("${classpath.module}/AndroidManifest.xml", it.text) }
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
                    beside = inputs.named,
                    checkTestSources = options.checkTestSources,
                    everyResource = inputs.kind == Kind.RESOURCE,
                    mergedManifest = inputs.manifest?.unsure == null,
                    sourceSet = if (inputs.kind == Kind.KOTLIN) classpath.facts.kind.name else "",
                    resources = if (inputs.kind == Kind.KOTLIN) classpath.facts.resources.map { it.toString() } else emptyList(),
                    resourcesStamp = inputs.resources,
                    backported = classpath.facts.backported.map { it.toString() },
                )
            val reply = loaders.ask(inputs.toolStamp, inputs.toolClasspath) { it.analyze(request) }
            Report(
                reply.exit,
                if (report.exists()) issues(report, shadow) else null,
                !reply.reused,
                reply.mergedManifest,
                reply.gathered.toSet(),
                reply.leftOut
            )
        }

    private fun issues(report: Path, shadow: Shadow): List<Issue> {
        val prefix = "${shadow.root}/"
        return parseXml(report).descendants("issue").map { issue ->
            val location = issue.descendants("location").firstOrNull()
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
            val resolved = inputs.kind != Kind.SCRIPT
            append("<project incomplete=\"true\">\n")
            append("<root dir=\"${escape(shadow.root.toString())}\"/>\n")
            classpath.boot.firstOrNull {
                it.fileName.toString() == "android.jar"
            }?.parent?.parent?.parent?.let { append("<sdk dir=\"${escape(it.toString())}\"/>\n") }
            append(
                "<module name=\"${escape(classpath.module)}\" android=\"${classpath.android}\" library=\"${classpath.library}\"" +
                    " compute_source_roots=\"false\""
            )
            if (classpath.compileTarget.isNotEmpty()) {
                append(" compile-sdk-version=\"${escape(classpath.compileTarget)}\"")
            }
            classpath.facts.desugaring?.let { append(" desugar=\"${escape(it)}\"") }
            if (inputs.kind == Kind.RESOURCE) {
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
                append("<merged-manifest file=\"${escape(manifest.toString())}\"/>\n")
            }
            if (resolved) {
                classpath.entries.forEach { append("<classpath jar=\"${escape(it.toString())}\"/>\n") }
            }
            if (compiled) {
                classpath.facts.annotations.forEach { append("<annotations file=\"${escape(it.toString())}\"/>\n") }
            }
            inputs.checks.forEach { append("<lint-checks jar=\"${escape(it.toString())}\"/>\n") }
            append("</module>\n</project>\n")
        }

    private fun escape(text: String): String =
        text.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
}

internal fun configurations(root: Path, relPath: String, exists: (Path) -> Boolean): List<String> {
    val directory = relPath.substringBeforeLast('/')
    val resources = directory.substringBeforeLast('/')
    val type = directory.substringAfterLast('/').substringBefore('-')
    val name = relPath.substringAfterLast('/')
    return runCatching { root.resolve(resources).listDirectoryEntries("{$type,$type-*}") }.getOrDefault(emptyList())
        .map { "$resources/${it.fileName}/$name" }
        .filter { it != relPath && exists(root.resolve(it)) }
        .sorted()
}

internal fun resourceRoots(relPath: String): List<String> {
    val own = relPath.substringBeforeLast('/').substringBeforeLast('/')
    return listOf(own, "${own.substringBeforeLast('/').substringBeforeLast('/')}/main/res").distinct()
}

internal fun resourcesBeside(root: Path, relPath: String): List<String> =
    resourceRoots(relPath).flatMap { resources ->
        entries(root.resolve(resources)).flatMap { type ->
            entries(type).filter { it.name.endsWith(XML) }.map { "$resources/${type.name}/${it.name}" }
        }
    }.filter { it != relPath }.sorted()

private fun entries(directory: Path): List<Path> =
    runCatching { directory.listDirectoryEntries() }.getOrDefault(emptyList())

internal fun declaredInSources(module: Path, message: String, exists: (Path) -> Boolean): Boolean {
    val parts = CLASS_NAME.find(message)?.groupValues?.get(1)?.split('.', '$').orEmpty()
    val packages = parts.takeWhile { it.firstOrNull()?.isLowerCase() == true }
    val outer = parts.getOrNull(packages.size) ?: return false
    val file = (packages + outer).joinToString("/")
    return runCatching { module.resolve("src").listDirectoryEntries() }.getOrDefault(emptyList()).any { sourceSet ->
        SOURCE_DIRECTORIES.any { directory -> SOURCE_KINDS.any { exists(sourceSet.resolve("$directory/$file$it")) } }
    }
}

private val SEVERITY_FLAGS = listOf("--fatal" to "FATAL", "--error" to "ERROR", "--warning" to "WARNING", "--info" to "INFORMATIONAL")
private const val INTERNAL_ERROR = "LintError"
private const val LEFT_OUT = "not checked, because they list the module's files:"
private const val GROOVY_SCRIPT = ".gradle"
private const val XML = ".xml"
private const val UNREPORTED = "the build was synced before a sync reported lint's jars: sync again"

private val ABOUT_THE_RUN = setOf("LintBaseline", "LintBaselineFixed", "ObsoleteLintCustomCheck")

/**
 * Lint marks `MissingClass` as a single-resource check but looks up classes in compiled output. Passing module sources to
 * lint would index them in the compiler environment shared by every file on that classpath.
 */
private const val MISSING_CLASS = "MissingClass"
private val CLASS_NAME = Regex("`([\\w.$]+)`")
private val SOURCE_DIRECTORIES = listOf("java", "kotlin")
private val SOURCE_KINDS = listOf(KOTLIN, ".java")
