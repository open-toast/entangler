package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.DetektCompiler
import com.toasttab.entangler.bridge.protocol.DetektProtocol
import com.toasttab.entangler.bridge.protocol.DetektReply
import com.toasttab.entangler.bridge.protocol.DetektRequest
import com.toasttab.entangler.bridge.protocol.DetektSource
import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.CompilerSettings
import com.toasttab.entangler.workspace.DETEKT
import com.toasttab.entangler.workspace.DETEKT_TYPED
import com.toasttab.entangler.workspace.KOTLIN
import com.toasttab.entangler.workspace.MAIN_SOURCES
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.Wiring
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.readSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration

internal class DetektAnalyzer(
    private val full: Boolean,
    private val host: Host,
    private val loaders: Loaders<DetektProtocol>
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
        val beside: List<DetektSource>,
        val generating: Boolean?,
        val jvmTarget: String?,
        val compiler: DetektCompiler,
        val setup: String,
    ) {
        fun against(classpath: ModuleClasspath, setup: String): Inputs =
            Inputs(
                target,
                toolClasspath,
                toolStamp,
                plugins,
                configs,
                baseline,
                buildUponDefaultConfig,
                classpath,
                beside,
                generating,
                jvmTarget,
                compiler,
                setup,
            )
    }

    private class Variant(
        val name: String,
        val inputs: Inputs
    )

    override val id = if (full) DETEKT_TYPED else DETEKT

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        val wiring = host.wirings.of(worktree)
        val (detekt, task) = wiring.detekt(target.relPath, full) ?: return Plan.NotApplicable
        if (detekt.classpath.isEmpty()) {
            return Plan.Skip("tool", detekt.unable?.let { "Gradle could not resolve detekt's jars: $it" } ?: UNREPORTED)
        }
        val tool = host.jars(worktree, detekt.classpath)
        tool.missing?.let { return Plan.Skip("tool", "$it is gone, a jar of detekt: sync again") }
        val rules = host.jars(worktree, detekt.pluginClasspath)
        rules.missing?.let { gone ->
            val fetched = gone.startsWith('/')
            return Plan.Skip("rules", if (fetched) "$gone is gone, a jar of detekt's rules: sync again" else "no worktree has built $gone")
        }
        val plugins = rules.files
        val classpath = if (full) host.classpath(target) { return it } else null
        val configs = task.configs.map { worktree.root.resolve(it) }
        configs.firstOrNull { !disk.exists(it) }?.let { return Plan.Skip("config", "$it is gone, a config of ${task.name}") }
        val baseline = task.baseline?.let { worktree.root.resolve(it) }?.takeIf(disk::exists)
        val bridge = host.home.bridges.resolve("bridge-detekt.jar")
        val toolClasspath = tool.files + listOf(bridge)
        val toolStamp = sha256("${tool.stamp}|${disk.stamp(bridge)}")
        val compiler = if (full) compiler(worktree, task.compiler) else DetektCompiler.PLAIN
        val compiled =
            listOf(
                compiler.languageVersion,
                compiler.apiVersion,
                compiler.arguments,
                disk.identity(compiler.plugins.map(Path::of)),
                compiler.pluginOptions,
                compiler.pluginsWhole,
            )
        val rest =
            (
                listOf(
                    full,
                    disk.identity(plugins),
                    disk.identity(configs),
                    task.buildUponDefaultConfig,
                    task.jvmTarget
                ) + compiled
                ).joinToString("|")
        val setup = sha256("$rest|${classpath?.identity}")
        val behind = classpath?.let { uncompiled(target, it) }.orEmpty()
        val named = classpath?.let { named(target, it) }.orEmpty()
        val beside = (behind.take(MAX_BESIDE) + named).distinctBy { it.relPath }.take(MAX_BESIDE).sortedBy { it.relPath }
        val generating = classpath?.takeIf { behind.size <= MAX_BESIDE }?.let { generating(target, it) }
        val inputs =
            Inputs(
                target,
                toolClasspath,
                toolStamp,
                plugins,
                configs,
                baseline,
                task.buildUponDefaultConfig,
                classpath,
                beside,
                generating,
                task.jvmTarget,
                compiler,
                setup,
            )
        val others =
            if (classpath == null || generating == null) {
                emptyList()
            } else {
                others(target, wiring, classpath).map { (name, other) ->
                    Variant(name, inputs.against(other, sha256("$rest|${other.identity}")))
                }
            }
        val written = sha256(beside.joinToString("|") { "${it.relPath}:${sha256(it.content)}" })
        val setups = listOf(setup) + others.map { it.inputs.setup }
        val fingerprint = listOf(toolStamp, setups.joinToString("+"), disk.identity(listOf(baseline)), written, generating).joinToString("#")
        return Plan.Run(fingerprint, classpath?.let { Plan.Session("detekt:$setup", "$id:${it.origin}", setups) }) { bridge(inputs, others) }
    }

    private fun others(target: Target, wiring: Wiring, usual: ModuleClasspath): List<Pair<String, ModuleClasspath>> {
        val owner = wiring.owner(target.relPath) ?: return emptyList()
        val sources = sourcesOf(target.relPath, usual.module)
        return owner.lint?.variants.orEmpty().values.flatten().distinct()
            .filter { !it.equals(usual.variant, ignoreCase = true) }
            .mapNotNull { variant -> host.models.of(target.worktree, usual.module, sources, variant)?.let { variant to it } }
            .filter { (_, classpath) -> names(target.content, usual.entries - classpath.entries.toSet(), host.disk::packages) }
    }

    private fun compiler(worktree: Worktree, reported: CompilerSettings?): DetektCompiler {
        if (reported == null) {
            return DetektCompiler.PLAIN
        }
        val jars = host.jars(worktree, reported.plugins)
        return DetektCompiler(
            languageVersion = reported.languageVersion,
            apiVersion = reported.apiVersion,
            arguments = reported.arguments,
            plugins = jars.files.map(Path::toString),
            pluginOptions = reported.pluginOptions.map { it.replace(CompilerSettings.CHECKOUT, "${worktree.root}/") },
            pluginsWhole = reported.unable == null && jars.missing == null,
        )
    }

    override fun trim(idle: Duration) {
        loaders.askCreated { it.trim(full, idle) }
    }

    override fun release(environments: Collection<String>): Int =
        loaders.askCreated { it.release(full, environments.toList()) }.sum()

    override fun kept(): String =
        "${loaders.askCreated { it.count(full) }.sum()} sessions"

    private fun uncompiled(target: Target, classpath: ModuleClasspath): List<DetektSource> {
        val root = target.worktree.root
        val own = root.resolve(target.relPath)
        val beside =
            classpath.sources.flatMap { directory ->
                runCatching {
                    Files.find(directory, Int.MAX_VALUE, { file, facts -> file != own && written(file, facts, classpath.compiled) })
                        .use { found -> found.map { it to Files.getLastModifiedTime(it) }.toList() }
                }.getOrDefault(emptyList())
            }
        val used =
            host.differing(target.worktree)
                .filter { file -> file.endsWith(KOTLIN) && "/$MAIN_SOURCES/" in file && classpath.uses.any { file.startsWith("$it/") } }
                .mapNotNull { file -> root.resolve(file).let { runCatching { it to Files.getLastModifiedTime(it) }.getOrNull() } }
        val newest = (beside + used).distinctBy { it.first }.sortedByDescending { it.second }.map { it.first }
        return (unbuilt(own, target.content, classpath.sources, classpath.friends) + newest)
            .distinct()
            .take(MAX_BESIDE + 1)
            .mapNotNull { file -> readSource(file)?.let { DetektSource(root.relativize(file).toString(), it) } }
    }

    private fun named(target: Target, classpath: ModuleClasspath): List<DetektSource> {
        val root = target.worktree.root
        return named(root.resolve(target.relPath), target.content, classpath.sources) { host.disk.names(it, ::topLevelNames) }
            .take(MAX_NAMED_SOURCES)
            .mapNotNull { file -> readSource(file)?.let { DetektSource(root.relativize(file).toString(), it) } }
    }

    private fun generating(target: Target, classpath: ModuleClasspath): Boolean? {
        val worktree = target.worktree
        if (host.wirings.outdated(worktree, target.relPath).isNotEmpty() || !classpath.modeled) {
            return null
        }
        val modules = classpath.uses + classpath.module
        val read = modules.map { "$it/" }
        val changed = host.differing(worktree).any { file -> !file.endsWith(KOTLIN) && read.any(file::startsWith) }
        return changed || modules.any { host.generatedFrom(worktree.root.resolve(it)) > classpath.compiled }
    }

    private fun written(file: Path, facts: BasicFileAttributes, since: Long): Boolean =
        facts.isRegularFile && facts.lastModifiedTime().toMillis() > since && file.toString().endsWith(KOTLIN)

    private fun bridge(inputs: Inputs, others: List<Variant>): Verdict {
        val usual = usual(inputs)
        if (usual.outcome != Outcome.OK) {
            return usual
        }
        val elsewhere = others.map { other -> other to ask(other.inputs, errorsOnly = true) }
        val failing =
            elsewhere.filter { (other, reply) -> reply.errors.isNotEmpty() && host.steady(inputs.target, other.inputs.classpath!!, other.name) }
                .flatMap { (other, reply) -> elsewhere(reply.errors, other.name) }
        val cold = usual.cold || elsewhere.any { (_, reply) -> !reply.reused }
        return Verdict(Outcome.OK, (usual.findings + failing).sortedWith(FINDING_ORDER), cold = cold)
    }

    private fun usual(inputs: Inputs): Verdict {
        val target = inputs.target
        val classpath = inputs.classpath
        val reply = ask(inputs, errorsOnly = false)
        val findings = reply.issues.map { Finding(id, it.rule, it.message, it.line, it.column) }.sortedWith(FINDING_ORDER)
        if (reply.errors.isEmpty()) {
            return Verdict(Outcome.OK, findings, cold = !reply.reused)
        }
        val shown =
            reply.errors.sortedWith(compareBy({ it.line }, { it.column })).distinctBy { it.message }.take(ERRORS_SHOWN)
                .joinToString("; ") { "${it.line}:${it.column} ${it.message.replace(LINE_BREAKS, " ").take(SHOWN_LENGTH)}" }
        val steady = classpath != null && host.steady(target, classpath)
        val told = inputs.generating?.takeIf { steady }?.let { compilerFindings(reply.errors, it) }.orEmpty()
        return Verdict(Outcome.DEGRADED, findings, "${reply.errors.size} compiler errors, first at $shown", !reply.reused, told)
    }

    private fun ask(inputs: Inputs, errorsOnly: Boolean): DetektReply {
        val target = inputs.target
        val classpath = inputs.classpath
        val request =
            DetektRequest(
                setup = inputs.setup,
                limit = if (full) host.settings.sessionLimit else LIGHT_SETUP_LIMIT,
                full = full,
                errorsOnly = errorsOnly,
                basePath = target.worktree.root.toString(),
                relPath = target.relPath,
                content = target.content,
                beside = inputs.beside,
                configs = inputs.configs.map { it.toString() },
                buildUponDefaultConfig = inputs.buildUponDefaultConfig,
                plugins = inputs.plugins.map { it.toString() },
                pluginsName = host.disk.identity(inputs.plugins),
                classpath = classpath?.let { (it.boot + it.entries).map(Path::toString) }.orEmpty(),
                friends = classpath?.friends.orEmpty().map { it.toString() },
                jvmTarget = inputs.jvmTarget,
                compiler = inputs.compiler,
                baseline = inputs.baseline?.let { host.baselines.detekt(it, target.relPath.substringAfterLast('/')).toString() },
            )
        return loaders.ask(inputs.toolStamp, inputs.toolClasspath) { it.analyze(request) }
    }
}

private val FINDING_ORDER = compareBy<Finding>({ it.line }, { it.column }, { it.rule }, { it.message })
private const val ERRORS_SHOWN = 3
private const val LIGHT_SETUP_LIMIT = 4
private const val MAX_BESIDE = 24
private const val UNREPORTED = "the build was synced before a sync reported detekt's jars: sync again"
