package com.toasttab.entangler.engine

import com.toasttab.entangler.bridge.protocol.DetektProtocol
import com.toasttab.entangler.bridge.protocol.DetektRequest
import com.toasttab.entangler.bridge.protocol.DetektSource
import com.toasttab.entangler.sha256
import com.toasttab.entangler.workspace.DETEKT
import com.toasttab.entangler.workspace.DETEKT_TYPED
import com.toasttab.entangler.workspace.KOTLIN
import com.toasttab.entangler.workspace.MAIN_SOURCES
import com.toasttab.entangler.workspace.ModuleClasspath
import com.toasttab.entangler.workspace.Tool
import com.toasttab.entangler.workspace.composeDetektVersion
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
        val setup: String,
    )

    override val id = if (full) DETEKT_TYPED else DETEKT

    override fun plan(target: Target): Plan {
        val worktree = target.worktree
        val disk = host.disk
        val wiring = host.wirings.of(worktree)
        val (detekt, task) = wiring.detekt(target.relPath, full) ?: return Plan.NotApplicable
        val version = detekt.version ?: return Plan.Skip("tool", "the build does not say which detekt ${task.name} runs")
        val tool =
            host.toolchain.tool(Tool.DETEKT, wiring.version(Tool.DETEKT, version)) ?: return Plan.Skip("tool", "detekt is not fetched yet")
        val plugins =
            detekt.plugins.flatMap { plugin ->
                val compose = composeDetektVersion(plugin)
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
        val configs = task.configs.map { worktree.root.resolve(it) }
        configs.firstOrNull { !disk.exists(it) }?.let { return Plan.Skip("config", "$it is gone, a config of ${task.name}") }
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
        val behind = classpath?.let { uncompiled(target, it) }.orEmpty()
        val beside = behind.take(MAX_BESIDE).sortedBy { it.relPath }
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
                setup,
            )
        val written = sha256(beside.joinToString("|") { "${it.relPath}:${sha256(it.content)}" })
        val fingerprint = listOf(toolStamp, setup, disk.identity(listOf(baseline)), written, generating).joinToString("#")
        return Plan.Run(fingerprint, classpath?.let { Plan.Session("detekt:$setup", "$id:${it.origin}") }) { bridge(inputs) }
    }

    override fun trim(idle: Duration) {
        loaders.askCreated { it.trim(full, idle) }
    }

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
                beside = inputs.beside,
                configs = inputs.configs.map { it.toString() },
                buildUponDefaultConfig = inputs.buildUponDefaultConfig,
                plugins = inputs.plugins.map { it.toString() },
                pluginsName = host.disk.identity(inputs.plugins),
                classpath = classpath?.let { (it.boot + it.entries).map(Path::toString) }.orEmpty(),
                friends = classpath?.friends.orEmpty().map { it.toString() },
                jvmTarget = inputs.jvmTarget,
                baseline = inputs.baseline?.let { host.baselines.detekt(it, target.relPath.substringAfterLast('/')).toString() },
            )
        val reply = loaders.ask(inputs.toolStamp, inputs.toolClasspath) { it.analyze(request) }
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
}

private val FINDING_ORDER = compareBy<Finding>({ it.line }, { it.column }, { it.rule }, { it.message })
private const val ERRORS_SHOWN = 3
private const val LIGHT_SETUP_LIMIT = 4
private const val MAX_BESIDE = 24
