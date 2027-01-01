/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.Against
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Built
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Held
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.MAX_SOURCES_BESIDE
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Rewritten
import com.toasttab.entangler.analyzer.api.SHOWN_LENGTH
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Tasked
import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.Unbuilt
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.again
import com.toasttab.entangler.analyzer.api.compiled
import com.toasttab.entangler.analyzer.api.holds
import com.toasttab.entangler.analyzer.api.kotlinIn
import com.toasttab.entangler.analyzer.api.named
import com.toasttab.entangler.analyzer.api.partial
import com.toasttab.entangler.analyzer.api.reaches
import com.toasttab.entangler.analyzer.api.rebuilding
import com.toasttab.entangler.analyzer.api.reread
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.analyzer.api.sourcesOf
import com.toasttab.entangler.analyzer.api.steady
import com.toasttab.entangler.analyzer.api.tasked
import com.toasttab.entangler.analyzer.api.tool.CompileError
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.api.topLevelNames
import com.toasttab.entangler.analyzer.api.unbuilt
import com.toasttab.entangler.analyzer.api.unlisted
import com.toasttab.entangler.analyzer.api.unsettled
import com.toasttab.entangler.analyzer.api.within
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.detekt.settings.UNRESOLVED_REFERENCE
import com.toasttab.entangler.analyzer.detekt.settings.compiledAs
import java.io.InputStream
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension

internal class DetektAnalyzer(
    private val full: Boolean,
    private val host: Host,
    private val tools: ToolPool<DetektSettings>
) : Analyzer {
    private data class Inputs(
        val target: Target,
        val toolClasspath: List<Path>,
        val toolStamp: String,
        val plugins: List<Path>,
        val configs: List<Path>,
        val baseline: Path?,
        val buildUponDefaultConfig: Boolean,
        val classpath: ModuleClasspath?,
        val own: Own,
        val beside: List<DetektSource>,
        val generating: Boolean?,
        val candidates: List<Path>,
        val jvmTarget: String?,
        val compiler: DetektCompiler,
        val setup: String,
        val stands: String?,
        val unrun: Unchecked?,
        val task: DetektTask,
        val java: List<Outpaced> = emptyList(),
        val outrun: List<Path> = emptyList(),
        val withheld: List<String> = emptyList(),
        val unfit: Int = 0,
        val asBuilt: Boolean = false,
    )

    private class Kept(
        val classes: List<String>,
        val outrun: List<Outrun>,
        val texts: Map<Path, String>,
        val rest: List<DetektSource>,
    )

    private class Outpaced(
        val file: Path,
        val built: Built,
        val written: Long,
        val entries: List<Held>,
        val held: Boolean,
    ) {
        val judged: String = "$file:$written:${built.held.map { "${it.path}@${it.written}" }}:${entries.map { it.path }}:$held"
    }

    private class Stood(
        val task: DetektTask,
        val tasked: Tasked?,
        val note: String?,
        val unrun: Unchecked?,
    )

    private class Others(
        val checked: List<Pair<String, ModuleClasspath>>,
        unchecked: String?,
        why: String?,
        module: String,
        task: String?,
    ) {
        val note: String? = unchecked?.let { "not checked for $it: $why" }

        val left: Unchecked? = unchecked?.let { Unchecked(module, listOf("compiler errors for $it"), task) }
    }

    private class Named(
        val file: Path,
        val relPath: String,
        val hash: String,
    )

    private class TaskSources(
        val named: List<Named>,
        val files: Set<Path>,
        val identity: String,
    )

    private class Own(
        val named: List<Named>,
        read: (List<Named>) -> List<DetektSource>
    ) {
        val sources by lazy { read(named) }
    }

    private class Changed(
        val relPath: String,
        val tasked: Boolean,
    ) : RuntimeException()

    private class Variant(
        val name: String,
        val inputs: Inputs
    )

    private val taskSources = host.spanned<Triple<Path, DetektTask, String?>, TaskSources>(TASK_SOURCES)
    private val listings = host.spanned<Path, List<Path>>(DETEKT_LISTED)
    private val held = ConcurrentHashMap<Path, WeakReference<DetektSource>>()
    private val hashes = Collections.synchronizedMap(WeakHashMap<DetektSource, String>())

    override val id = if (full) DETEKT_TYPED else DETEKT
    override val cost = if (full) TYPED_COST else COST
    override val establishes = if (full) setOf(Ground.COMPILES) else emptySet()
    override val standIn = DetektStandIn(full)
    override val tooling = DetektTooling

    override fun plan(target: Target): Plan {
        val checkout = target.checkout
        val disk = host.files
        val wiring = host.build.wiring(checkout)
        if (SCRIPTS.any(target.relPath::endsWith)) {
            host.unlisted(checkout)?.let { return it }
        }
        val (detekt, plain) = wiring.detekt(target.relPath, full) ?: return host.uncovered(target, wiring, full)
        if (detekt.classpath.isEmpty()) {
            return Plan.Skip(
                "tool",
                detekt.unable?.let { "Gradle could not resolve detekt's jars: $it" } ?: UNREPORTED,
                sync =
                detekt.unable == null
            )
        }
        val tool = host.build.jars(checkout, detekt.classpath)
        tool.missing?.let { return Plan.Skip("tool", "$it is gone, a jar of detekt: sync again", sync = true) }
        tool.partial?.let { return Plan.Skip("tool", partial(it)) }
        val rules = host.build.jars(checkout, detekt.pluginClasspath)
        rules.missing?.let { gone ->
            val fetched = gone.startsWith('/')
            return if (fetched) {
                Plan.Skip(
                    "rules",
                    "$gone is gone, a jar of detekt's rules: sync again",
                    sync = true
                )
            } else {
                wiring.unbuilt("rules", gone)
            }
        }
        rules.partial?.let { return Plan.Skip("rules", partial(it)) }
        val plugins = rules.files
        val stood = if (full) stood(target, wiring, detekt.tasks(target.relPath, true)) else Stood(plain, null, null, null)
        val task = stood.task
        val tasked = stood.tasked
        tasked?.rewriting?.let { seen -> return Plan.Run("rewriting|${seen.path}", null) { rebuilding(seen) } }
        val classpath = if (full) settled(target, host.compiled(target, tasked) { return it }) { return it } else null
        classpath?.classes?.unsettled?.let { return unsettled(it, classpath.classes.settles) }
        val configs = task.configs.map { checkout.root.resolve(it) }
        configs.firstOrNull { !disk.exists(it) }?.let { return Plan.Skip("config", "$it is gone, a config of ${task.name}") }
        val baseline = task.baseline?.let { checkout.root.resolve(it) }?.takeIf(disk::exists)
        val half = host.tools.directory.resolve(TOOL_HALF)
        val toolClasspath = tool.files + listOf(half)
        val toolStamp = sha256("${tool.stamp}|${disk.stamp(half)}")
        val compiler = if (full) compiler(checkout, task.compiler) else DetektCompiler.PLAIN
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
            (listOf(full, disk.identity(plugins), disk.identity(configs), task.buildUponDefaultConfig, task.jvmTarget) + compiled)
                .joinToString("|")
        val setup = sha256("$rest|${classpath?.identity}")
        val own = checkout.root.resolve(target.relPath)
        val set =
            if (full) {
                taskSources.get(Triple(checkout.root, task, classpath?.module)) { (root, reading, module) -> sources(root, reading, module) }
            } else {
                null
            }
        val newer = classpath?.let { newer(target, it) }.orEmpty()
        val behind = classpath?.let { uncompiled(target, it, newer.map { (file, _) -> file }) }.orEmpty()
        val named = classpath?.let { named(target, it) }.orEmpty()
        val lent = classpath?.stale.orEmpty().filter { it != own }
        val edited = classpath?.let { edited(target, it) }.orEmpty()
        val candidates = (newer.map { (file, _) -> file } + lent + edited.map { (file, _) -> file }).distinct()
        val first = classpath?.let { first(target, it, candidates) }.orEmpty()
        val beside =
            (first + named + lent + behind)
                .asSequence()
                .distinct()
                .filter { set == null || it !in set.files }
                .mapNotNull { named(checkout.root, it) }
                .take(MAX_SOURCES_BESIDE)
                .sortedBy { it.relPath }
                .toList()
        val generating = classpath?.takeIf { behind.size <= MAX_SOURCES_BESIDE }?.let { generating(target, it) }
        val java = classpath?.let { java(target, it) }.orEmpty()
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
                Own(set?.named.orEmpty().filter { it.relPath != target.relPath }) { read(it, tasked = true) },
                emptyList(),
                generating,
                candidates,
                task.jvmTarget,
                compiler,
                setup,
                stood.note,
                stood.unrun,
                task,
                java.filter { it.held },
                (lent + newer.map { (file, _) -> file }).distinct(),
            )
        val known = classpath?.takeIf { generating != null }?.let { settled(target, wiring, it) } ?: Others(emptyList(), null, null, "", null)
        val recent = known.checked.firstOrNull { (_, other) -> other.classes.unsettled != null }?.second
        if (recent != null) {
            return unsettled(checkNotNull(recent.classes.unsettled), recent.classes.settles)
        }
        val others =
            known.checked.map { (name, other) ->
                Variant(name, inputs.copy(classpath = other, setup = sha256("$rest|${other.identity}")))
            }
        val around = Own(beside) { read(it, tasked = false) }
        val written = sha256(beside.joinToString("|") { "${it.relPath}:${it.hash}" })
        val setups = listOf(setup) + others.map { it.inputs.setup }
        val times = (newer + edited).joinToString("|") { (file, time) -> "$file:${time.toMillis()}" } + java.joinToString("") { "|${it.judged}" }
        val read =
            listOf(
                toolStamp,
                setups.joinToString("+"),
                disk.identity(listOf(baseline)),
                written,
                generating,
                sha256(times),
                known.note,
                set?.identity,
                stood.note,
            )
        val fingerprint = read.joinToString("#")
        return Plan.Run(
            fingerprint,
            classpath?.let {
                Plan.Session("detekt:$setup", "$id:${it.origin}", setups)
            }
        ) { both(inputs, around, others, known) }
    }

    private inline fun settled(target: Target, classpath: ModuleClasspath, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
        if (classpath.classes.unsettled == null) {
            return classpath
        }
        host.reread(target, classpath)
        return host.again(target, classpath, otherwise)
    }

    private fun settled(target: Target, wiring: Synced, usual: ModuleClasspath): Others {
        val found = others(target, wiring, usual)
        val recent = found.checked.map { it.second }.filter { it.classes.unsettled != null }
        if (recent.isEmpty()) {
            return found
        }
        recent.forEach { host.reread(target, it) }
        return others(target, wiring, usual)
    }

    override fun reads(target: Target, changed: String): Boolean {
        val checkout = target.checkout
        val root = checkout.root
        val wiring = host.build.wiring(checkout)
        if (wiring.reads(target.relPath, changed)) {
            return true
        }
        val (detekt, plain) =
            wiring.detekt(target.relPath, full)
                ?: return SCRIPTS.any(target.relPath::endsWith) && host.build.resyncs(checkout, target.relPath, changed)
        val tasks = if (full) detekt.tasks(target.relPath, true) else listOf(plain)
        val settings = tasks.flatMap { it.configs + listOfNotNull(it.baseline) + it.compiler?.plugins.orEmpty() }
        if (
            within(root, changed, detekt.classpath + detekt.pluginClasspath + settings) ||
            root.resolve(changed).normalize().startsWith(host.tools.directory)
        ) {
            return true
        }
        if (!full) {
            return false
        }
        if (host.build.resyncs(checkout, target.relPath, changed) || (changed.endsWith(KOTLIN) && tasks.any { it.covers(changed) })) {
            return true
        }
        val owner = wiring.owner(target.relPath)?.takeIf { it.dir.isNotEmpty() } ?: return false
        if (within(root, changed, listOf(owner.dir))) {
            return true
        }
        val compiled = owner.compiling(target.relPath).mapNotNull { host.build.compiled(checkout, owner.dir, it) }
        val classpaths = compiled + listOfNotNull(host.build.classpath(checkout, owner.dir, sourcesOf(target.relPath, owner.dir)))
        val reported = owner.classpaths.values.flatten()
        return classpaths.isEmpty() || classpaths.any { it.holds(root, changed) || it.reaches(root, changed, wiring, reported) }
    }

    override fun against(target: Target): Against? {
        if (!full) {
            return null
        }
        val wiring = host.build.wiring(target.checkout)
        val (detekt, _) = wiring.detekt(target.relPath, true) ?: return null
        val stood = stood(target, wiring, detekt.tasks(target.relPath, true))
        return Against(stood.tasked, stood.note)
    }

    private fun stood(target: Target, wiring: Synced, tasks: List<DetektTask>): Stood {
        val first = tasks.first()
        val owner = wiring.owner(target.relPath)
        val named = { task: DetektTask -> owner?.named(task.name) ?: task.name }
        val tasked = tasked(target, first, named(first), owner)
        val skip = tasked?.skip
        if (skip == null || skip.sync || tasked.rewriting != null) {
            return Stood(first, tasked, null, null)
        }
        val why = if (first.compile == null) skip.reason else "what ${named(first)} checks it against is ${skip.reason}"
        return tasks
            .drop(1)
            .filter { it.compile != null }
            .firstNotNullOfOrNull { other ->
                val built = host.tasked(target, other.compile)
                built?.classpath?.let { classpath ->
                    val unrun = Unchecked(classpath.module, listOf("what ${named(first)} $STOOD_FOR"), named(first))
                    Stood(other, built, "checked as ${named(other)} does: $why", unrun)
                }
            }
            ?: Stood(first, tasked, null, null)
    }

    private fun tasked(target: Target, task: DetektTask, named: String, owner: ProjectWiring?): Tasked? {
        if (task.compile != null) {
            return host.tasked(target, task.compile)
        }
        if (owner == null || owner.compiling(target.relPath).isEmpty()) {
            return null
        }
        return Tasked(null, Plan.Skip("classpath", "what $named resolves types against is not known: ${task.unknown ?: UNLINKED}"))
    }

    private fun sources(root: Path, task: DetektTask, module: String?): TaskSources {
        val files = task.files(root) { tree -> walked(root, listOfNotNull(module), listOf(tree)).getValue(tree) }.sorted()
        val named = files.mapNotNull { file -> host.files.sourceName(file)?.let { Named(file, root.relativize(file).toString(), it) } }
        return TaskSources(named, files.toSet(), sha256(named.joinToString("|") { "${it.relPath}:${it.hash}" }))
    }

    private fun read(named: List<Named>, tasked: Boolean): List<DetektSource> =
        named.map { file -> held[file.file]?.get()?.takeIf { it.relPath == file.relPath && hashes[it] == file.hash } ?: read(file, tasked) }

    private fun read(named: Named, tasked: Boolean): DetektSource {
        val content = host.files.source(named.file)?.takeIf { sha256(it) == named.hash } ?: throw Changed(named.relPath, tasked)
        val source = DetektSource(named.relPath, content)
        hashes[source] = named.hash
        held[named.file] = WeakReference(source)
        return source
    }

    private fun others(target: Target, wiring: Synced, usual: ModuleClasspath): Others {
        val owner = wiring.owner(target.relPath) ?: return Others(emptyList(), null, null, "", null)
        val task = usual.task
        if (task == null) {
            val variants = owner.compile?.apart?.variants.orEmpty().filter { !it.equals(usual.variant, ignoreCase = true) }
            val why = owner.unread(target.relPath)?.let { (unread, reason) -> "the sync could not read what $unread compiles against: $reason" }
            return Others(emptyList(), variants.joinToString(", ").takeIf { it.isNotEmpty() }, why ?: UNREAD, usual.module, null)
        }
        val lacking = { other: ModuleClasspath -> names(target.content, usual.entries - other.entries.toSet(), host.files::packages) }
        val tasks = owner.compiling(target.relPath).filter { it != task }
        val root = target.checkout.root
        val shown = { file: Path -> if (file.startsWith(root)) root.relativize(file) else file }
        val walked = mutableMapOf<Path, List<Pair<Path, Long>>>()
        val lacks = { classpath: ModuleClasspath ->
            classpath.unbuilt.firstOrNull()?.let { set ->
                "${set.named} are not built here" + set.builder?.let { " ($it builds them)" }.orEmpty()
            }
                ?: classpath.entries.firstOrNull { !host.files.exists(it) }?.let { "${shown(it)} is not built here" }
                ?: behind(target, classpath, shown) { path -> walked.getOrPut(path) { latest(root, classpath.uses + classpath.module, path) } }
        }
        val differing = {
            tasks
                .mapNotNull { other -> host.build.compiled(target.checkout, usual.module, other)?.let { other to it } }
                .filter { (_, classpath) -> classpath.variant != usual.variant && lacking(classpath) }
                .map { (other, classpath) -> Triple(other, classpath, lacks(classpath)) }
        }
        val seen = differing()
        val read =
            if (seen.any { it.third != null }) {
                val sources = sourcesOf(target.relPath, usual.module)
                seen.filter { it.third != null }.forEach { host.build.reread(target.checkout, usual.module, sources, it.first) }
                differing()
            } else {
                seen
            }
        val (whole, partial) = read.partition { it.third == null }
        val first = partial.firstOrNull()
        return Others(
            whole.map { (_, classpath, _) -> classpath.variant to classpath },
            partial.joinToString(", ") { (_, classpath, _) -> classpath.variant }.takeIf { it.isNotEmpty() },
            first?.third,
            usual.module,
            first?.let { owner.named(it.first) },
        )
    }

    private fun behind(target: Target, classpath: ModuleClasspath, shown: (Path) -> Path, latest: (Path) -> List<Pair<Path, Long>>): String? {
        val own = target.checkout.root.resolve(target.relPath)
        val later = { inputs: List<Path>, since: Long ->
            inputs.flatMap(latest).firstOrNull { (file, written) -> file != own && written >= since }?.first
        }
        val mine = classpath.inputs ?: return "no sync read what ${classpath.task} compiles"
        if (classpath.compiled <= 0) {
            return "nothing says when its classes were compiled"
        }
        later(mine, classpath.compiled)?.let { return "its classes were compiled before ${shown(it)} was written" }
        classpath.unsure.firstOrNull()?.let { return it }
        return classpath.built.firstNotNullOfOrNull { built ->
            val inputs = built.inputs ?: return@firstNotNullOfOrNull "no sync read what ${built.set.named} are compiled from"
            later(inputs, built.oldest)?.let { "${built.set.named} were compiled before ${shown(it)} was written" }
        }
    }

    private fun latest(root: Path, modules: List<String>, path: Path): List<Pair<Path, Long>> =
        walked(root, modules, listOf(path)).getValue(path).sortedByDescending { it.second }.take(LATEST_KEPT)

    private fun compiler(checkout: Checkout, reported: CompilerSettings?): DetektCompiler {
        if (reported == null) {
            return DetektCompiler.PLAIN
        }
        val jars = host.build.jars(checkout, reported.plugins)
        return DetektCompiler(
            languageVersion = reported.languageVersion,
            apiVersion = reported.apiVersion,
            arguments = reported.arguments,
            plugins = jars.files.map(Path::toString),
            pluginOptions = reported.pluginOptions.map { it.replace(CompilerSettings.CHECKOUT, "${checkout.root}/") },
            pluginsWhole = reported.unable == null && jars.missing == null && jars.partial == null,
        )
    }

    override fun trim(idle: Duration) {
        tools.askCreated(id) { it.trim(idle) }
    }

    override fun release(environments: Collection<String>): Int =
        tools.askCreated(id) { it.release(environments.toList()) }.sum()

    override fun kept(): String =
        "${tools.askCreated(id) { it.count() }.sum()} sessions"

    private fun uncompiled(target: Target, classpath: ModuleClasspath, newest: List<Path>): List<Path> =
        (unbuilt(target.checkout.root.resolve(target.relPath), target.content, classpath.sources, classpath.friends) + newest).distinct()

    private fun newer(target: Target, classpath: ModuleClasspath): List<Pair<Path, FileTime>> {
        val root = target.checkout.root
        val own = root.resolve(target.relPath)
        val trees = (classpath.sources + classpath.built.flatMap { it.inputs ?: it.set.sources }).distinct()
        val walked = walked(root, classpath.uses + classpath.module, trees)
        val beside =
            classpath.sources
                .flatMap(walked::getValue)
                .filter { (file, written) -> file != own && written > classpath.compiled && file.toString().endsWith(KOTLIN) }
        val made =
            classpath.built.flatMap { built ->
                (built.inputs ?: built.set.sources)
                    .flatMap(walked::getValue)
                    .filter { (file, written) -> file != own && written >= built.oldest && file.toString().endsWith(KOTLIN) }
                    .filter { (file, _) -> built.root == root || lent(root, file, built) }
            }
        return (beside + made)
            .distinctBy { it.first }
            .sortedByDescending { it.second }
            .map { (file, written) -> file to FileTime.fromMillis(written) }
    }

    private fun walked(root: Path, modules: List<String>, trees: List<Path>): Map<Path, List<Pair<Path, Long>>> {
        val held = modules.map { root.resolve(it).resolve(SOURCES_DIRECTORY) }
        val holding = trees.associateWith { tree -> held.firstOrNull(tree::startsWith) ?: tree }
        val holders = holding.values.distinct()
        val found = holders.zip(host.build.written(holders)).toMap()
        return holding.mapValues { (tree, holder) ->
            found.getValue(holder).let { files -> if (holder == tree) files else files.filter { (file, _) -> file.startsWith(tree) } }
        }
    }

    private fun java(target: Target, classpath: ModuleClasspath): List<Outpaced> {
        val root = target.checkout.root
        val generated = classpath.resources.map { it.jar }
        val wanted = wanted(target.content)
        val named = { file: Path -> setOf(file.nameWithoutExtension) }
        val sets =
            classpath.built.map { Triple(it, it.inputs ?: it.set.sources, it.set.sources) } +
                listOfNotNull(classpath.itself).map { Triple(it, classpath.sources, classpath.sources) }
        val walked = walked(root, classpath.uses + classpath.module, sets.flatMap { (_, trees, _) -> trees }.distinct())
        return sets.flatMap { (built, trees, roots) ->
            trees
                .flatMap(walked::getValue)
                .filter { (file, written) -> file.toString().endsWith(JAVA) && written >= built.oldest }
                .filter { (file, _) -> roots.firstOrNull(file::startsWith)?.let { wanted.declares(it, file, named) } == true }
                .filter { (file, _) -> built.root == root || lent(root, file, built) }
                .map { (file, written) ->
                    val packaged = roots.first(file::startsWith).relativize(file.parent).joinToString("/")
                    val compiled = compiled(target.checkout, built.root, file)
                    val name = file.nameWithoutExtension
                    val old = built.held.filter { it.written in 1..written && !current(it.path, packaged, name, written, compiled) }
                    val typed = built.held.any { holds(it.path, packaged, name) }
                    val behind = old.filter { !typed || it.path !in generated || holds(it.path, packaged, name) }
                    Outpaced(file, built, written, behind, built.held.isEmpty() || behind.isNotEmpty())
                }
        }
    }

    private fun compiled(checkout: Checkout, root: Path, file: Path): List<Path> {
        val relPath = checkout.root.relativize(file).toString()
        val project = host.build.wiring(checkout).owner(relPath) ?: return emptyList()
        return project.sources
            .orEmpty()
            .filterValues { directories -> directories.any { relPath.startsWith("$it/") } }
            .keys
            .flatMap { task -> JAVA_COMPILERS.mapNotNull { project.outputs[task.removeSuffix(KOTLIN_COMPILER) + it] } }
            .map(root::resolve)
    }

    private fun current(entry: Path, packaged: String, name: String, written: Long, compiled: List<Path>): Boolean {
        val fresh = { directory: Path ->
            typed(directory.resolve(packaged), name).takeIf { files -> files.isNotEmpty() && files.all { it.toFile().lastModified() > written } }
        }
        if (!entry.toString().endsWith(JAR)) {
            return fresh(entry) != null
        }
        val jarred = jarred(entry, packaged, name) ?: return false
        return compiled.mapNotNull(fresh).any { files ->
            files.map { it.name }.toSet() == jarred.keys &&
                files.all { file -> runCatching { Files.readAllBytes(file) }.getOrNull()?.contentEquals(jarred.getValue(file.name)) == true }
        }
    }

    private fun holds(entry: Path, packaged: String, name: String): Boolean {
        if (entry.toString().endsWith(JAR)) {
            return jarred(entry, packaged, name).orEmpty().isNotEmpty()
        }
        return typed(entry.resolve(packaged), name).isNotEmpty()
    }

    private fun typed(directory: Path, name: String): List<Path> =
        runCatching { directory.listDirectoryEntries() }.getOrDefault(emptyList()).filter { typed(it.name, name) }

    private fun typed(file: String, name: String): Boolean =
        file == name + CLASS || (file.startsWith("$name$") && file.endsWith(CLASS))

    private fun jarred(jar: Path, packaged: String, name: String): Map<String, ByteArray>? =
        runCatching {
            ZipFile(jar.toFile()).use { zip ->
                zip
                    .entries()
                    .asSequence()
                    .filter { it.name.substringBeforeLast('/', "") == packaged && typed(it.name.substringAfterLast('/'), name) }
                    .associate { it.name.substringAfterLast('/') to zip.getInputStream(it).use(InputStream::readAllBytes) }
            }
        }
            .getOrNull()

    private fun outpaced(inputs: Inputs, findings: List<Finding>, cold: Boolean): Verdict {
        val root = inputs.target.checkout.root
        val behind =
            inputs.java.distinctBy { it.built.set.named }.map { found ->
                val relPath = root.relativize(found.file).toString()
                val task = found.entries.firstNotNullOfOrNull { it.writer }
                val set = found.built.set.copy(task = task, behind = "$relPath, which declares ${found.file.nameWithoutExtension}")
                Triple(relPath, set, found.entries)
            }
        val sets = behind.joinToString(", ") { (_, set, entries) -> "${set.named} are behind ${set.behind}${within(root, set, entries)}" }
        return Verdict(
            Outcome.DEGRADED,
            findings,
            "not analyzed yet: $sets. ${behind.first().first} is Java, which is not read as source. Check again once they are built. $UP_TO_DATE",
            cold,
            unbuilt = behind.map { (_, set, _) -> set },
            against = inputs.classpath?.described(host.files::exists),
        )
    }

    private fun outrun(inputs: Inputs, reply: ToolReply): Verdict? {
        val root = inputs.target.checkout.root
        val read = inputs.beside.mapTo(mutableSetOf()) { root.resolve(it.relPath) }
        val files = inputs.outrun.filter { it in read }
        if (reply.apart.isEmpty() || files.isEmpty()) {
            return null
        }
        val placed = placed(inputs, files)
        val sets = behindSets(root, placed)
        val first = root.relativize(files.first()).toString()
        val behind = sets.ifEmpty { "the classes the file compiles against are behind $first" }
        val error = reply.apart.minWith(compareBy({ it.line }, { it.column }))
        val shown = "${error.line}:${error.column} ${error.message.replace(LINE_BREAKS, " ").take(SHOWN_LENGTH)}"
        val waiting =
            placed.map { (relPath, set, entries) -> set.copy(task = entries.firstNotNullOfOrNull { it.writer } ?: set.task, behind = relPath) }
        return Verdict(
            Outcome.DEGRADED,
            emptyList(),
            "not analyzed yet: $behind. Read as source, ${placed.firstOrNull()?.first ?: first} gives the file " +
                "${reply.apart.size} compiler errors that it does not have against those classes, first at $shown " +
                "Check again once they are compiled.",
            !reply.reused,
            unbuilt = waiting,
            against = inputs.classpath?.described(host.files::exists),
        )
    }

    private fun placed(inputs: Inputs, files: List<Path>): List<Triple<String, Unbuilt, List<Held>>> {
        val root = inputs.target.checkout.root
        val made = inputs.classpath?.built.orEmpty() + listOfNotNull(inputs.classpath?.itself)
        return files
            .mapNotNull { file ->
                made.firstOrNull { built -> (built.inputs ?: built.set.sources).any(file::startsWith) }?.let { file to it }
            }
            .distinctBy { (_, built) -> built.set.named }
            .map { (file, built) -> Triple(root.relativize(file).toString(), built.set, holding(Behind(built.set, file, ""), built)) }
    }

    private fun behindSets(root: Path, placed: List<Triple<String, Unbuilt, List<Held>>>): String =
        placed.joinToString(", ") { (relPath, set, entries) ->
            val compiler = set.builder?.let { " ($it compiles them)" }.orEmpty()
            "${set.named} are behind $relPath" + if (entries.isEmpty()) compiler else within(root, set, entries)
        }

    private fun rested(inputs: Inputs, errors: List<CompileError>, cold: Boolean): Verdict {
        val root = inputs.target.checkout.root
        val tasked = inputs.own.named.mapTo(mutableSetOf()) { it.file }
        val files = inputs.outrun.filter { it !in tasked }
        val placed = placed(inputs, files)
        val behind = behindSets(root, placed).ifEmpty { "the classes the file compiles against are behind ${root.relativize(files.first())}" }
        val read = inputs.beside.count { root.resolve(it.relPath) in files }
        val why =
            if (inputs.unfit > 0) {
                "source may lead from the file to ${read + inputs.unfit} of them, and $read are read as source."
            } else {
                val error = errors.minWith(compareBy({ it.line }, { it.column }))
                "kept from their classes and read beside $read of them as source, the file has ${errors.size} compiler errors, " +
                    "first at ${error.line}:${error.column} ${error.message.replace(LINE_BREAKS, " ").take(SHOWN_LENGTH)}"
            }
        val waiting =
            placed.map { (relPath, set, entries) -> set.copy(task = entries.firstNotNullOfOrNull { it.writer } ?: set.task, behind = relPath) }
        return Verdict(
            Outcome.DEGRADED,
            emptyList(),
            "not analyzed yet: $behind. ${files.size} files were written since the classes the file compiles against were compiled: " +
                "$why Check again once they are compiled.",
            cold,
            unbuilt = waiting,
            against = inputs.classpath?.described(host.files::exists),
        )
    }

    private fun within(root: Path, set: Unbuilt, entries: List<Held>): String {
        if (entries.isEmpty()) {
            return " ($UNWRITTEN them)"
        }
        return entries.joinToString(" and", ", in") { entry ->
            val shown = if (entry.path.startsWith(root)) root.relativize(entry.path) else entry.path
            val writer = entry.writer?.let { "${set.copy(task = it).builder} writes it" } ?: "$UNWRITTEN it"
            " $shown ($writer)"
        }
    }

    private fun holding(found: Behind, built: Built?): List<Held> {
        val written = runCatching { Files.getLastModifiedTime(found.file).toMillis() }.getOrDefault(Long.MAX_VALUE)
        val writers = listOf(null, built?.set?.task)
        val compiled = built?.held.orEmpty().filter { it.written > 0 && (it.path.toString().endsWith(JAR) || it.writer in writers) }
        return compiled.filter { it.written <= written }.ifEmpty { compiled }
    }

    private fun lent(root: Path, file: Path, built: Built): Boolean {
        val copy = built.root.resolve(root.relativize(file))
        val written = runCatching { Files.getLastModifiedTime(copy).toMillis() }.getOrDefault(Long.MAX_VALUE)
        return written >= built.oldest || host.files.identity(listOf(file)) != host.files.identity(listOf(copy))
    }

    private fun edited(target: Target, classpath: ModuleClasspath): List<Pair<Path, FileTime>> {
        val root = target.checkout.root
        val roots = classpath.built.flatMap { it.set.sources }
        return host.build
            .differing(target.checkout)
            .filter { it.endsWith(KOTLIN) }
            .map(root::resolve)
            .filter { file -> roots.any(file::startsWith) }
            .mapNotNull { file -> runCatching { file to Files.getLastModifiedTime(file) }.getOrNull() }
    }

    private fun first(target: Target, classpath: ModuleClasspath, candidates: List<Path>): List<Path> {
        val roots = classpath.sources + classpath.built.flatMap { it.set.sources }
        val wanted = wanted(target.content)
        val names = { file: Path -> host.files.names(file, ::topLevelNames) }
        return candidates.filter { file -> roots.firstOrNull(file::startsWith)?.let { wanted.declares(it, file, names) } == true }
    }

    private fun source(root: Path, file: Path): DetektSource? =
        host.files.source(file)?.let { DetektSource(root.relativize(file).toString(), it) }

    private fun named(root: Path, file: Path): Named? =
        host.files.sourceName(file)?.let { Named(file, root.relativize(file).toString(), it) }

    private fun named(target: Target, classpath: ModuleClasspath): List<Path> =
        named(
            target.checkout.root.resolve(target.relPath),
            target.content,
            classpath.sources,
            { listings.get(it, ::kotlinIn) },
        ) { host.files.names(it, ::topLevelNames) }

    private fun generating(target: Target, classpath: ModuleClasspath): Boolean? {
        val checkout = target.checkout
        if (host.build.outdated(target) || !classpath.modeled) {
            return null
        }
        val modules = classpath.uses + classpath.module
        val read = modules.map { "$it/" }
        val changed = host.build.differing(checkout).any { file -> !file.endsWith(KOTLIN) && read.any(file::startsWith) }
        return changed || modules.any { host.build.generatedFrom(checkout.root.resolve(it)) > classpath.compiled }
    }

    private fun both(planned: Inputs, around: Own, others: List<Variant>, known: Others): Verdict {
        val inputs =
            try {
                planned.own.sources
                planned.copy(beside = around.sources)
            } catch (changed: Changed) {
                val note = (if (changed.tasked) CHANGED_SINCE else CHANGED_BESIDE).format(changed.relPath)
                return Verdict(Outcome.FAILED, emptyList(), note, unsettled = true, outrun = true)
            }
        val (usual, beside) = usual(inputs)
        if (usual.outcome == Outcome.DEGRADED && inputs.stands != null) {
            return Verdict(
                usual.outcome,
                usual.findings,
                listOfNotNull(inputs.stands, usual.note).joinToString("; "),
                usual.cold,
                usual.errors,
                unbuilt = usual.unbuilt,
                against = usual.against,
                compiler = usual.compiler,
                doubt = usual.doubt,
                unchecked = inputs.unrun,
            )
        }
        if (usual.outcome != Outcome.OK) {
            return usual
        }
        val elsewhere =
            try {
                others.map { other -> other to ask(other.inputs.copy(beside = beside), errorsOnly = true) }
            } catch (failure: Throwable) {
                val changed = { other: Variant ->
                    val classpath = checkNotNull(other.inputs.classpath)
                    if (host.steady(inputs.target, classpath, other.name)) {
                        rewritten(inputs.target, classpath)
                    } else {
                        Rewritten("the ${other.name} classpath is another now or lacks an entry", null)
                    }
                }
                others.firstNotNullOfOrNull(changed)?.let { return rebuilding(it.and("and the run failed: ${said(failure)}")) }
                throw failure
            }
        others.firstNotNullOfOrNull { rewritten(inputs.target, checkNotNull(it.inputs.classpath)) }?.let { return rebuilding(it) }
        elsewhere.firstOrNull { (_, reply) -> reply.outcome == ToolOutcome.UNSURE }?.let { (other, reply) ->
            return Verdict(Outcome.FAILED, emptyList(), "for ${other.name}, ${reply.note}", !reply.reused)
        }
        val failing =
            elsewhere
                .filter { (other, reply) ->
                    reply.errors.isNotEmpty() &&
                        reply.doubt == null &&
                        host.steady(inputs.target, checkNotNull(other.inputs.classpath), other.name)
                }
                .flatMap { (other, reply) -> elsewhere(reply.errors, other.name) }
        val doubted = elsewhere.filter { (_, reply) -> reply.doubt != null }
        val unloaded = doubted.map { (other, reply) -> "not checked for ${other.name}: ${reply.doubt}" }
        val cold = usual.cold || elsewhere.any { (_, reply) -> !reply.reused }
        val classpath = inputs.classpath
        val unsure = classpath?.unsure.orEmpty()
        val uncompared = unsure.joinToString("; ").takeIf { it.isNotEmpty() }
        val behind = BEHIND_UNCHECKED.takeIf { unsure.isNotEmpty() }
        val rules =
            inputs.unrun?.rules.orEmpty() +
                listOfNotNull(behind) +
                known.left?.rules.orEmpty() +
                doubted.map { (other, _) -> "compiler errors for ${other.name}" } +
                usual.unchecked?.rules.orEmpty()
        val left = classpath?.takeIf { rules.isNotEmpty() }?.let { Unchecked(it.module, rules, inputs.unrun?.task ?: known.left?.task) }
        val note =
            (listOfNotNull(inputs.stands, uncompared, known.note) + unloaded + listOfNotNull(usual.note)).joinToString("; ").takeIf {
                it.isNotEmpty()
            }
        return Verdict(Outcome.OK, (usual.findings + failing).sortedWith(FINDING_ORDER), note, cold, unchecked = left)
    }

    private fun usual(inputs: Inputs): Pair<Verdict, List<DetektSource>> {
        val whole = inputs.classpath?.entries?.all(host.files::exists) == true
        val kept = kept(inputs)
        val start = kept?.let { beside(inputs, it, emptyList()) } ?: asBuilt(inputs) ?: inputs
        if (start.unfit > 0) {
            return rested(start, emptyList(), cold = false) to start.beside
        }
        val first = asked(start, whole) { return rebuilding(it) to start.beside }
        val sourced = sourced(start, first.errors)
        val more = unsupplied(start, first.errors, sourced)
        val again =
            when {
                more.isEmpty() -> start
                kept != null -> beside(inputs, kept, more)
                else -> start.copy(beside = (more + start.beside).distinctBy { it.relPath }.take(MAX_SOURCES_BESIDE).sortedBy { it.relPath })
            }
        if (again.unfit > 0) {
            return rested(again, emptyList(), !first.reused) to again.beside
        }
        val reply = if (more.isEmpty()) first else asked(again, whole) { return rebuilding(it) to start.beside }
        return told(again, reply, whole, sourced) to again.beside
    }

    private fun kept(inputs: Inputs): Kept? {
        val root = inputs.target.checkout.root
        val read = inputs.beside.mapTo(mutableSetOf()) { root.resolve(it.relPath) }
        val tasked = inputs.own.named.mapTo(mutableSetOf()) { it.file }
        val files = inputs.outrun.filter { it !in tasked }
        if (files.all { it in read }) {
            return null
        }
        val texts = files.mapNotNull { file -> host.files.text(file)?.let { file to it } }.toMap()
        val outrun = texts.keys.map { Outrun(it, host.files.names(it, ::topLevelNames)) }
        val classes = outrun.flatMap { compiledAs(root.relativize(it.file).toString(), texts.getValue(it.file), it.names) }
        return Kept(classes.distinct().sorted(), outrun, texts, inputs.beside.filter { root.resolve(it.relPath) !in texts })
    }

    private fun beside(inputs: Inputs, kept: Kept, pulled: List<DetektSource>): Inputs {
        val root = inputs.target.checkout.root
        val seeds = pulled + kept.rest
        val reached = reached(listOf(inputs.target.content) + seeds.map { it.content }, kept.outrun, kept.texts::get)
        val sources = reached.map { source(root, it) }
        val all = (pulled + sources.filterNotNull() + kept.rest).distinctBy { it.relPath }
        return inputs.copy(
            beside = all.take(MAX_SOURCES_BESIDE).sortedBy { it.relPath },
            withheld = kept.classes,
            unfit = (all.size - MAX_SOURCES_BESIDE).coerceAtLeast(0) + sources.count { it == null },
        )
    }

    private fun asBuilt(inputs: Inputs): Inputs? {
        val classpath = inputs.classpath ?: return null
        val root = inputs.target.checkout.root
        val tasked = inputs.own.named.mapTo(mutableSetOf()) { it.file }
        val changed = inputs.outrun.filter { it !in tasked }
        if (changed.isEmpty()) {
            return null
        }
        val wiring = host.build.wiring(inputs.target.checkout)
        val owner = wiring.owner(inputs.target.relPath) ?: return null
        val made = classpath.built + listOfNotNull(classpath.itself)
        val holding = { file: Path -> made.firstOrNull { built -> built.inputs?.any(file::startsWith) == true } }
        val sets = changed.map { holding(it) ?: return null }.distinct()
        if (owner.generates.any { it.startsWith(KAPT) } || sets.any { !sameBuild(inputs, owner, it) }) {
            return null
        }
        val read = changed + tasked + listOf(root.resolve(inputs.target.relPath))
        val others = unchanged(inputs, downstream(wiring, root, made, sets), read) ?: return null
        val texts = changed.associateWith { host.files.text(it) ?: return null }
        val following = following(texts, others, host.files::text) ?: return null
        val all = changed + following.files
        val generated = { file: Path -> holding(file)?.let { file.startsWith(root.resolve(it.set.module).resolve(BUILD_DIRECTORY)) } != false }
        val resourced = following.texts.values.any(RESOURCE_CLASS::containsMatchIn)
        if (
            all.any { !it.toString().endsWith(KOTLIN) || generated(it) } ||
            all.mapNotNull(holding).distinct().any { !alike(inputs, owner, it, made, resourced) }
        ) {
            return null
        }
        val declared = following.texts.mapValues { (_, text) -> declaredAnywhere(text).orEmpty() }
        val mine = inputs.own.named.flatMapTo(topLevelNames(inputs.target.content).toMutableSet()) { host.files.names(it.file, ::topLevelNames) }
        if (declared.values.any { names -> names.any(mine::contains) }) {
            return null
        }
        val beside = (inputs.beside + following.files.map { source(root, it) ?: return null }).distinctBy { it.relPath }
        if (beside.size > MAX_SOURCES_BESIDE) {
            return null
        }
        val classes = all.flatMap { compiledAs(root.relativize(it).toString(), following.texts.getValue(it), declared.getValue(it)) }
        return inputs.copy(beside = beside.sortedBy { it.relPath }, withheld = classes.distinct().sorted(), asBuilt = true)
    }

    private fun sameBuild(inputs: Inputs, owner: ProjectWiring, built: Built): Boolean =
        built.root == inputs.target.checkout.root && built.set.module == inputs.classpath?.module && built.set.build == owner.build

    private fun alike(inputs: Inputs, owner: ProjectWiring, built: Built, made: List<Built>, resourced: Boolean): Boolean {
        val classpath = inputs.classpath ?: return false
        val root = inputs.target.checkout.root
        val task = built.set.task?.substringAfterLast(':') ?: return false
        if (task == classpath.task) {
            return sameBuild(inputs, owner, built)
        }
        val mine = inputs.task.compiler?.takeIf { it.unable == null } ?: return false
        val friends = classpath.friends.toSet()
        val befriended = owner.friends?.get(task)?.map(root::resolve) ?: return false
        val against = owner.classpaths[task]?.map(root::resolve) ?: return false
        val entries = (classpath.boot + classpath.entries).toSet()
        val resources = if (resourced) emptySet() else owner.compile?.resources.orEmpty().keys.mapTo(mutableSetOf(), root::resolve)
        val here = made.filter { sameBuild(inputs, owner, it) && it.held.isNotEmpty() }
        val written = { sets: List<Built> -> sets.flatMapTo(mutableSetOf()) { written(owner, root, it) } }
        val friendly = written(here.filter { set -> set.held.all { it.path in friends } })
        val given = written(here)
        return sameBuild(inputs, owner, built) &&
            owner.detekt?.compiled(task) == mine to inputs.task.jvmTarget &&
            built.held.isNotEmpty() &&
            built.held.all { it.path in friends } &&
            befriended.all { it in friends || it in friendly || !host.files.exists(it) } &&
            against.all { it in entries || it in given || it in resources || !host.files.exists(it) }
    }

    private fun written(owner: ProjectWiring, root: Path, built: Built): List<Path> {
        val task = built.set.task?.substringAfterLast(':') ?: return emptyList()
        val tasks = listOf(task) + JAVA_COMPILERS.map { task.removeSuffix(KOTLIN_COMPILER) + it }
        return tasks.mapNotNull { owner.outputs[it] }.map(root::resolve)
    }

    private fun downstream(wiring: Synced, root: Path, made: List<Built>, sets: List<Built>): List<Built> {
        val found = sets.toMutableList()
        do {
            val held = found.flatMapTo(mutableSetOf()) { built -> built.held.flatMap { listOf("${it.path}", "${root.relativize(it.path)}") } }
            val next = made.filter { it !in found && against(wiring, root, it)?.none(held::contains) != true }
            found += next
        } while (next.isNotEmpty())
        return found
    }

    private fun against(wiring: Synced, root: Path, built: Built): List<String>? {
        val task = built.set.task?.substringAfterLast(':') ?: return null
        val sources = built.set.sources.firstOrNull()?.takeIf { it.startsWith(root) } ?: return null
        return wiring.owner(root.relativize(sources).toString())?.classpaths?.get(task)
    }

    private fun unchanged(inputs: Inputs, sets: List<Built>, read: List<Path>): List<Path>? {
        val classpath = inputs.classpath ?: return null
        val root = inputs.target.checkout.root
        val known = read.toSet()
        val trees = sets.flatMap { it.inputs ?: return null }.distinct()
        val walked = walked(root, classpath.uses + classpath.module, trees)
        val others =
            sets.flatMap { built ->
                val made = root.resolve(built.set.module).resolve(BUILD_DIRECTORY)
                built.inputs
                    .orEmpty()
                    .flatMap(walked::getValue)
                    .filter { (file, _) -> file !in known && (file.toString().endsWith(KOTLIN) || file.toString().endsWith(JAVA)) }
                    .filter { (file, written) ->
                        if (written >= built.oldest) {
                            return null
                        }
                        file.toString().endsWith(KOTLIN) || file.startsWith(made)
                    }
                    .map { it.first }
            }
        return others.distinct().takeIf { it.size <= MAX_FOLLOWED }
    }

    private inline fun asked(inputs: Inputs, whole: Boolean, rebuilt: (Rewritten) -> Nothing): ToolReply =
        try {
            ask(inputs, errorsOnly = false)
        } catch (failure: Throwable) {
            val moved = inputs.classpath?.let { moved(inputs.target, it, whole) } ?: throw failure
            rebuilt(moved.and("and the run failed: ${said(failure)}"))
        }

    private fun said(failure: Throwable): String =
        failure.toString().lineSequence().first().take(SHOWN_LENGTH)

    private fun unsupplied(inputs: Inputs, errors: List<CompileError>, sourced: List<Path>): List<DetektSource> {
        val root = inputs.target.checkout.root
        val own = root.resolve(inputs.target.relPath)
        val read = (inputs.own.named.map { it.relPath } + inputs.beside.map { it.relPath }).mapTo(mutableSetOf(), root::resolve)
        val files = (sourced + inputs.candidates).filter { it != own && it !in read }
        return declarers(errors.map { it.message }, files, host.files::source).take(MAX_SOURCES_BESIDE).mapNotNull { source(root, it) }
    }

    private fun told(inputs: Inputs, answered: ToolReply, whole: Boolean, declaring: List<Path>): Verdict {
        val exact =
            inputs.asBuilt &&
                answered.doubt == null &&
                answered.unchecked.isEmpty() &&
                (answered.errors + answered.apart).none { error -> MERGED.any(error.kind::contains) }
        val own = exact && answered.errors.isEmpty() && answered.apart.isNotEmpty()
        val reply =
            if (own) {
                ToolReply(answered.outcome, answered.note, emptyList(), answered.apart, null, answered.reused, emptyList(), null, emptyList())
            } else {
                answered
            }
        val sourced = if (own) sourced(inputs, reply.errors) else declaring
        val target = inputs.target
        val classpath = inputs.classpath
        classpath?.let { rewritten(target, it) }?.let { return rebuilding(it) }
        if (reply.outcome == ToolOutcome.UNSURE) {
            return Verdict(Outcome.FAILED, emptyList(), reply.note, !reply.reused)
        }
        val findings = reply.findings.map { Finding(id, it.rule, it.message, it.line, it.column) }.sortedWith(FINDING_ORDER)
        if (inputs.java.isNotEmpty()) {
            return outpaced(inputs, findings, !reply.reused)
        }
        if (reply.errors.isEmpty()) {
            outrun(inputs, reply)?.let { return it }
            val left = classpath?.takeIf { reply.unchecked.isNotEmpty() }?.let { Unchecked(it.module, reply.unchecked, null) }
            return Verdict(Outcome.OK, findings, reply.note, !reply.reused, unchecked = left)
        }
        val shown =
            reply.errors
                .sortedWith(compareBy({ it.line }, { it.column }))
                .distinctBy { it.message }
                .take(ERRORS_SHOWN)
                .joinToString("; ") { "${it.line}:${it.column} ${it.message.replace(LINE_BREAKS, " ").take(SHOWN_LENGTH)}" }
        classpath?.let { moved(target, it, whole) }?.let { return rebuilding(it.and("and the file has compiler errors")) }
        val unloaded = reply.doubt.takeUnless { reply.errors.all { error -> error.kind == CompileError.SYNTAX } }
        val said =
            "${reply.errors.size} compiler errors, first at $shown" +
                classpath?.assumed?.let { " $it" }.orEmpty() +
                unloaded?.let { "; $it" }.orEmpty()
        val against = classpath?.described(host.files::exists)
        val messages = reply.errors.map { it.message }
        val lacked = lacked(inputs, messages)
        if (lacked.isNotEmpty()) {
            val missing = lacked.joinToString(", ") { set -> set.named + set.builder?.let { " ($it builds them)" }.orEmpty() }
            val assumed = classpath?.assumed?.let { " $it" }.orEmpty()
            return Verdict(Outcome.DEGRADED, findings, "not built here: $missing.$assumed", !reply.reused, unbuilt = lacked, against = against)
        }
        val all = compilerFindings(reply.errors, generating = false)
        val made = classpath?.built.orEmpty() + listOfNotNull(classpath?.itself)
        val outdated = behind(target.checkout.root, target.content, messages, made, sourced + inputs.candidates, host.files::source)
        if (outdated.isNotEmpty()) {
            val root = target.checkout.root
            val placed = outdated.map { found -> found to holding(found, made.firstOrNull { it.set.named == found.set.named }) }
            val sets =
                placed.joinToString(", ") { (found, entries) ->
                    val compiler = found.set.builder?.let { " ($it compiles them)" }.orEmpty()
                    "${found.set.named} are behind ${found.set.behind}" + if (entries.isEmpty()) compiler else within(root, found.set, entries)
                }
            val waiting =
                placed.map { (found, entries) ->
                    entries.firstNotNullOfOrNull { it.writer }?.let { found.set.copy(task = it) }
                        ?: found.set
                }
            return Verdict(
                Outcome.DEGRADED,
                findings,
                "not analyzed yet: $sets. ${unread(inputs, outdated.first(), reply.errors)} Check again once they are compiled.",
                !reply.reused,
                unbuilt = waiting,
                against = against,
            )
        }
        val stale = resourcesBehind(target.checkout.root, messages, classpath?.resources.orEmpty())
        if (stale.isNotEmpty()) {
            val sets =
                stale.joinToString(", ") { set ->
                    "${set.named} is behind ${set.behind}" +
                        set.builder?.let { " ($it generates it)" }.orEmpty()
                }
            return Verdict(
                Outcome.DEGRADED,
                findings,
                "not analyzed yet: $sets. Check again once it is generated.",
                !reply.reused,
                unbuilt = stale,
                against = against,
            )
        }
        if (inputs.withheld.isNotEmpty() && !exact) {
            return rested(inputs, reply.errors, !reply.reused)
        }
        val steady = classpath != null && host.steady(target, classpath)
        val unsure = classpath?.unsure.orEmpty()
        val told =
            inputs.generating?.takeIf { steady && unsure.isEmpty() && unloaded == null }?.let { compilerFindings(reply.errors, it) }.orEmpty()
        val certain = told.size == all.size || reply.errors.all { it.kind == CompileError.SYNTAX }
        val doubt =
            when {
                certain -> null
                unsure.isNotEmpty() -> unsure.first()
                inputs.generating == null -> "what the file compiles against is not known for certain"
                !steady -> "the classes it compiles against are missing or were changing"
                unloaded != null -> UNLOADED
                else -> "the build may have code yet to generate"
            }
        val absent =
            ungenerated(inputs, reply.errors.sortedWith(compareBy({ it.line }, { it.column })), sourced)
                ?: return Verdict(Outcome.DEGRADED, findings, said, !reply.reused, told, against = against, compiler = all, doubt = doubt)
        val first = told.firstOrNull { UNRESOLVED.find(it.message)?.groupValues?.get(1) == absent.first }
        val noted = told.map { if (it === first) it.copy(message = "${it.message} ${absent.second}") else it }
        return Verdict(
            Outcome.DEGRADED,
            findings,
            "$said ${absent.second}",
            !reply.reused,
            noted,
            against = against,
            compiler = all,
            doubt = doubt,
        )
    }

    private fun unread(inputs: Inputs, behind: Behind, errors: List<CompileError>): String {
        val target = inputs.target
        val relPath = target.checkout.root.relativize(behind.file).toString()
        val content =
            (inputs.own.sources + inputs.beside).firstOrNull { it.relPath == relPath }?.content
                ?: return "$relPath was not among the ${inputs.own.named.size + inputs.beside.size} files read as source."
        val read = "Read as source, $relPath did not give the compiler ${behind.name}"
        unknownPackage(target.content, content, behind.name, errors.map { it.line to it.message })?.let {
            return "$read: the compiler knows a package from the classes it has of it, and has none of $it."
        }
        val beside = inputs.beside.filter { it.relPath != relPath } + DetektSource(target.relPath, target.content)
        val own = inputs.copy(target = Target(target.checkout, relPath, content), beside = beside)
        val error = runCatching { ask(own, errorsOnly = true) }.getOrNull()?.errors?.minWithOrNull(compareBy({ it.line }, { it.column }))
        val erring = error?.let { "${it.line}:${it.column}: ${it.message.replace(LINE_BREAKS, " ").take(SHOWN_LENGTH).trimEnd('.')}" }
        return read + erring?.let { ", and has a compiler error of its own at $it" }.orEmpty() + "."
    }

    private fun ungenerated(inputs: Inputs, errors: List<CompileError>, sourced: List<Path>): Pair<String, String>? {
        val classpath = inputs.classpath ?: return null
        val set = generating(inputs) ?: return null
        val content = inputs.target.content
        val own = { error: CompileError, name: String ->
            !filed(content, classpath.sources, setOf(name)) &&
                sourced.none { name in host.files.names(it, ::topLevelNames) } &&
                ownName(content, classpath.sources, name, error.line, error.column)
        }
        return errors
            .firstNotNullOfOrNull { error -> UNRESOLVED.find(error.message)?.groupValues?.get(1)?.takeIf { !error.library && own(error, it) } }
            ?.let { it to ungenerated(it, set) }
    }

    private fun generating(inputs: Inputs): Unbuilt? {
        val target = inputs.target
        return inputs.classpath?.generates?.takeIf { it.sources.any(target.checkout.root.resolve(target.relPath)::startsWith) }
    }

    private fun sourced(inputs: Inputs, errors: List<CompileError>): List<Path> {
        val classpath = inputs.classpath
        if (classpath == null || errors.none { UNRESOLVED.containsMatchIn(it.message) }) {
            return emptyList()
        }
        val target = inputs.target
        val roots = classpath.sources + (classpath.built.map { it.set } + classpath.unbuilt).flatMap { it.sources }
        return declaring(target.checkout.root.resolve(target.relPath), target.content, roots) { host.files.names(it, ::topLevelNames) }
    }

    private fun lacked(inputs: Inputs, errors: List<String>): List<Unbuilt> {
        val unresolved = errors.mapNotNullTo(mutableSetOf()) { UNRESOLVED.find(it)?.groupValues?.get(1) }
        val sets = inputs.classpath?.unbuilt.orEmpty()
        if (unresolved.isEmpty() || sets.isEmpty()) {
            return emptyList()
        }
        val target = inputs.target
        val own = target.checkout.root.resolve(target.relPath)
        val names = { file: Path -> host.files.names(file, ::topLevelNames) }
        return sets.filter { set ->
            filed(target.content, set.sources, unresolved) ||
                named(own, target.content, set.sources, declared = names).any { names(it).any(unresolved::contains) } ||
                generated(set, own, target.content, inputs.classpath?.sources.orEmpty(), unresolved)
        }
    }

    private fun rewritten(target: Target, classpath: ModuleClasspath): Rewritten? {
        val changed = classpath.classes.changed() ?: return null
        host.reread(target, classpath)
        return Rewritten("$changed changed", changed)
    }

    private fun moved(target: Target, classpath: ModuleClasspath, whole: Boolean): Rewritten? {
        host.reread(target, classpath)
        val now = host.again(target, classpath) { return Rewritten.without(it) }
        val gone = classpath.entries.firstOrNull { !host.files.exists(it) }
        if (!changedUnder(classpath.stamp, now.stamp, whole, gone == null)) {
            return null
        }
        return if (now.stamp !=
            classpath.stamp
        ) {
            Rewritten("the classpath was read again and is another", null)
        } else {
            Rewritten("$gone is gone", gone)
        }
    }

    private fun ask(inputs: Inputs, errorsOnly: Boolean): ToolReply {
        val target = inputs.target
        val classpath = inputs.classpath
        val settings =
            DetektSettings(
                full = full,
                errorsOnly = errorsOnly,
                own = inputs.own.sources,
                beside = inputs.beside,
                configs = inputs.configs.map { it.toString() },
                buildUponDefaultConfig = inputs.buildUponDefaultConfig,
                plugins = inputs.plugins.map { it.toString() },
                pluginsName = host.files.identity(inputs.plugins),
                classpath = classpath?.let { (it.boot + it.entries).map(Path::toString) }.orEmpty(),
                friends = classpath?.friends.orEmpty().map { it.toString() },
                jvmTarget = inputs.jvmTarget,
                compiler = inputs.compiler,
                baseline =
                inputs.baseline?.let {
                    host.baselines.slice(it, target.relPath.substringAfterLast('/'), ::detektBaseline).toString()
                },
                sought = full && generating(inputs) != null,
                withheld = inputs.withheld,
            )
        val request =
            ToolRequest(
                path = target.checkout.root.resolve(target.relPath).toString(),
                content = target.content,
                checkout = target.checkout.root.toString(),
                environment = inputs.setup,
                limit = if (full) host.limits.sessions else LIGHT_SETUP_LIMIT,
                settings = settings,
            )
        return tools.ask(id, inputs.toolStamp, inputs.toolClasspath) { it.analyze(request) }
    }
}

internal fun changedUnder(planned: String, now: String, whole: Boolean, wholeNow: Boolean): Boolean =
    now != planned || (whole && !wholeNow)

private val FINDING_ORDER = compareBy<Finding>({ it.line }, { it.column }, { it.rule }, { it.message })
internal val UNRESOLVED = Regex(UNRESOLVED_REFERENCE)
private const val ERRORS_SHOWN = 3
private const val JAVA = ".java"
private const val UNWRITTEN = "no sync read which task writes"
private const val UP_TO_DATE =
    "A task Gradle finds up to date writes nothing: they were then compiled from what the file holds now, " +
        "and running the task with --rerun, which Gradle 7.6 and later have, writes them again."
private const val KOTLIN_COMPILER = "Kotlin"
private val JAVA_COMPILERS = listOf("JavaWithJavac", "Java")
private const val CLASS = ".class"
private const val JAR = ".jar"
private const val LATEST_KEPT = 2
private const val MAX_FOLLOWED = 1_000
private const val KAPT = "kapt"
private const val BUILD_DIRECTORY = "build"
private val RESOURCE_CLASS = Regex("""\bR\b""")
private val MERGED = listOf("REDECLARATION", "CONFLICTING", "AMBIGUITY")

private const val SOURCES_DIRECTORY = "src"
private const val UNREAD = "the sync read no classpath of the file's compile task"
private const val STOOD_FOR = "finds against the classes of its own variant"
private const val UNLINKED = "its sync found no compile task that compiles against it"
private const val UNLOADED = "a compiler plugin of its compile task was not loaded"
private const val BEHIND_UNCHECKED = "findings that depend on classes that may be behind their sources"
private const val LIGHT_SETUP_LIMIT = 4
private const val CHANGED_SINCE = "%s, which the file's detekt task reads with it, was written while the file waited to be analyzed"
private const val CHANGED_BESIDE = "%s, which the file is read beside, was written while the file waited to be analyzed"
private const val UNREPORTED = "the build was synced before a sync reported detekt's jars: sync again"

internal const val DETEKT = "detekt"

internal const val TASK_SOURCES = "detekt task sources"

internal const val DETEKT_LISTED = "directories listed for detekt"

internal const val DETEKT_TYPED = "detekt-tr"
private const val COST = 30
private const val TYPED_COST = 40

private val SCRIPTS = listOf(KOTLIN, "${KOTLIN}s")
private const val TOOL_HALF = "analyzer-detekt-tool.jar"

internal fun Synced.detekt(relPath: String, typed: Boolean): Pair<DetektWiring, DetektTask>? =
    nearest(relPath) { project -> project.detekt?.let { detekt -> detekt.task(relPath, typed)?.let { detekt to it } } }
