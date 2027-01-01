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

package com.toasttab.entangler.analyzer.lint

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Ground
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.KOTLIN
import com.toasttab.entangler.analyzer.api.KeptTree
import com.toasttab.entangler.analyzer.api.MAIN_SOURCES
import com.toasttab.entangler.analyzer.api.MAX_SOURCES_BESIDE
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.NOTE_LENGTH
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.Rewritten
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.api.UNCOMPARED_FINDINGS
import com.toasttab.entangler.analyzer.api.Unchecked
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.awaiting
import com.toasttab.entangler.analyzer.api.classpaths
import com.toasttab.entangler.analyzer.api.holds
import com.toasttab.entangler.analyzer.api.isResource
import com.toasttab.entangler.analyzer.api.kotlinIn
import com.toasttab.entangler.analyzer.api.named
import com.toasttab.entangler.analyzer.api.partial
import com.toasttab.entangler.analyzer.api.reaches
import com.toasttab.entangler.analyzer.api.rebuilding
import com.toasttab.entangler.analyzer.api.reread
import com.toasttab.entangler.analyzer.api.sha256
import com.toasttab.entangler.analyzer.api.sourcesOf
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.api.topLevelNames
import com.toasttab.entangler.analyzer.api.unbuilt
import com.toasttab.entangler.analyzer.api.unlisted
import com.toasttab.entangler.analyzer.api.unsettled
import com.toasttab.entangler.analyzer.api.within
import com.toasttab.entangler.analyzer.lint.settings.LintFolders
import com.toasttab.entangler.analyzer.lint.settings.LintSettings
import com.toasttab.entangler.analyzer.lint.settings.LintSource
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

internal class LintAnalyzer(
    private val host: Host
) : Analyzer {
    override val id = LINT
    override val cost = COST
    override val restsOn = setOf(Ground.SOURCE, Ground.COMPILES)
    override val standIn = LintStandIn
    override val tooling = LintTooling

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
        val named: List<Named>,
        val resources: String,
        val folders: TestFolders,
        val task: String?,
        val model: Path?,
        val synced: List<String>,
    )

    private class Named(
        val file: Path,
        val hash: String,
    )

    private data class Merging(
        val root: Path,
        val classpath: ModuleClasspath,
    )

    private enum class Kind {
        KOTLIN,
        SCRIPT,
        RESOURCE,
        MANIFEST,
    }

    private val tools = host.tools.pool(LintSettings::class.java)
    private val lintCache = host.scratch.cache.resolve("lint").createDirectories()
    private val mergedFrom = ConcurrentHashMap<Path, String>()
    private val heldResources = host.fresh<List<Path>, String>()
    private val listings = host.spanned<Path, List<Path>>(LINT_LISTED)
    private val resourceListings = host.spanned<Path, List<Path>>(LINT_LISTED)
    private val manifests = host.spanned<Merging, LintManifest?>(LINT_MANIFESTS)

    override fun plan(target: Target): Plan {
        val checkout = target.checkout
        val disk = host.files
        val kind =
            when {
                target.relPath.endsWith(KOTLIN) -> Kind.KOTLIN
                target.relPath.substringAfterLast('/') in PROJECT_SCRIPTS -> Kind.SCRIPT
                isResource(target.relPath) -> Kind.RESOURCE
                target.relPath.substringAfterLast('/') == MANIFEST -> Kind.MANIFEST
                else -> return Plan.NotApplicable
            }
        host.unlisted(checkout)?.let { return it }
        val wiring = host.build.wiring(checkout)
        val owner = wiring.owner(target.relPath) ?: return uncovered(target)
        if (kind == Kind.SCRIPT && owner.dir != target.relPath.substringBeforeLast('/', "")) {
            return uncovered(target)
        }
        val lint = owner.lint ?: return uncovered(target)
        if (kind == Kind.MANIFEST) {
            val task = owner.tasks.filterValues { it == setOf(LINT) }.keys.minOrNull()?.let(owner::named)
            return Plan.Skip(
                "manifest",
                "a manifest is not a file lint is run on here" + task?.let { ": $it reads it, so run that with Gradle" }.orEmpty()
            )
        }
        if (lint.classpath.isEmpty()) {
            return Plan.Skip("tool", lint.unable?.let { "Gradle could not resolve lint's jars: $it" } ?: UNREPORTED, sync = lint.unable == null)
        }
        val tool = host.build.jars(checkout, lint.classpath)
        tool.missing?.let { return Plan.Skip("tool", "$it is gone, a jar of lint: sync again", sync = true) }
        tool.partial?.let { return Plan.Skip("tool", partial(it)) }
        val checks =
            lint.checks.map { check ->
                when {
                    !check.endsWith(".jar") -> return Plan.Skip("rules", UNRESOLVED, sync = true)

                    check.startsWith('/') -> {
                        Path.of(check).takeIf(disk::exists)
                            ?: return Plan.Skip("rules", "$check is gone, a jar of lint's checks: sync again", sync = true)
                    }

                    else -> {
                        val built = host.build.built(checkout, check) ?: return wiring.unbuilt("rules", check)
                        host.build.whole(built) ?: return Plan.Skip("rules", partial(check))
                    }
                }
            }
        val groovy = lint.groovy.map(Path::of).filter(disk::exists)
        val found = classpaths(target, kind, owner.dir, groovy) { return it }
        val recent = found.filter { kind != Kind.SCRIPT && it.classes.unsettled != null }
        recent.forEach { host.reread(target, it) }
        val classpaths = if (recent.isEmpty()) found else classpaths(target, kind, owner.dir, groovy) { return it }
        if (kind != Kind.SCRIPT) {
            classpaths.firstOrNull {
                it.classes.unsettled != null
            }?.let { return unsettled(checkNotNull(it.classes.unsettled), it.classes.settles) }
        }
        val baseline = lint.baseline?.let { checkout.root.resolve(it) }?.takeIf(disk::exists)
        val config = lint.config?.let { checkout.root.resolve(it) }
        val half = host.tools.directory.resolve(TOOL_HALF)
        val toolClasspath = tool.files + groovy + listOf(half)
        val toolStamp = sha256("${tool.stamp}|${disk.stamp(listOf(half) + groovy)}")
        val listed = { directory: Path -> resourceListings.get(directory, ::entries) }
        val beside = if (kind == Kind.RESOURCE) resourcesBeside(checkout.root, target.relPath, listed) else emptyList()
        val around = directoryConfigs(target) + listOfNotNull(CATALOG.takeIf { kind == Kind.SCRIPT })
        val synced = owner.compile?.libraries.orEmpty().values.flatten().filter { it.startsWith('/') }.distinct()
        val runs =
            classpaths.map { classpath ->
                val loaded = checks + classpath.checks
                val manifest = manifests.get(Merging(checkout.root, classpath)) { lintManifest(it.root, it.classpath, disk, mergedFrom) }
                val named = if (kind == Kind.KOTLIN) named(target, classpath) else emptyList()
                val resources = if (kind == Kind.KOTLIN) held(classpath.facts.resources) else ""
                val folders = if (kind == Kind.KOTLIN) existing(classpath.facts.tests, disk::exists) else TestFolders.NONE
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
                        folders,
                        lintTask(lint, classpath.variant)?.let(owner::named),
                        classpath.origin.takeIf { classpath.modeled && disk.exists(it.resolve("${classpath.variant}$XML")) },
                        synced,
                    )
                val settings =
                    loaded + listOf(config, baseline) + (around + beside).map { checkout.root.resolve(it) } + manifest?.reads.orEmpty()
                val read = sha256(named.joinToString("|") { "${it.file}:${it.hash}" })
                val answered =
                    listOf(folders.unit, folders.instrumented, folders.fixtures).joinToString("#") { directories ->
                        directories.joinToString("|") { checkout.root.relativize(it).toString() }
                    }
                val parts =
                    listOf(
                        toolStamp,
                        disk.identity(settings),
                        manifest?.unsure.orEmpty(),
                        environment(inputs),
                        read,
                        resources,
                        answered,
                    )
                inputs to parts.joinToString("#")
            }
        val first = runs.first().first
        val kept = Plan.Session("$id:${environment(first)}", "$id:${first.classpath.origin}", runs.map { environment(it.first) })
        return Plan.Run(runs.joinToString("+") { it.second }, kept) { together(runs.map { analyze(it.first) }) }
    }

    private fun uncovered(target: Target): Plan =
        host.awaiting(target, "whether lint is run on the file is known once") ?: Plan.NotApplicable

    override fun reads(target: Target, changed: String): Boolean {
        val checkout = target.checkout
        val root = checkout.root
        val kotlin = target.relPath.endsWith(KOTLIN)
        val script = target.relPath.substringAfterLast('/') in PROJECT_SCRIPTS
        val manifest = target.relPath.substringAfterLast('/') == MANIFEST
        if (!kotlin && !script && !manifest && !isResource(target.relPath)) {
            return false
        }
        val wiring = host.build.wiring(checkout)
        if (wiring.reads(target.relPath, changed)) {
            return true
        }
        val resyncs = { host.build.resyncs(checkout, target.relPath, changed) }
        val owner = wiring.owner(target.relPath) ?: return resyncs()
        if (script && owner.dir != target.relPath.substringBeforeLast('/', "")) {
            return resyncs()
        }
        val lint = owner.lint ?: return resyncs()
        if (manifest) {
            return false
        }
        val settings =
            lint.classpath + lint.checks + lint.groovy + listOfNotNull(lint.baseline, lint.config) + directoryConfigs(target) + CATALOG
        if (
            within(root, changed, settings) ||
            root.resolve(changed).normalize().startsWith(host.tools.directory) ||
            host.build.resyncs(checkout, target.relPath, changed)
        ) {
            return true
        }
        if (owner.dir.isEmpty()) {
            return false
        }
        if (within(root, changed, resourceRoots(target.relPath) + owner.dir)) {
            return true
        }
        val sources = if (kotlin) sourcesOf(target.relPath, owner.dir) else MAIN_SOURCES
        val asked = if (kotlin) host.build.asked(checkout, owner.dir, sources) else emptyList()
        val classpaths = asked + listOfNotNull(host.build.classpath(checkout, owner.dir, sources))
        val reported = owner.classpaths.values.flatten()
        return classpaths.isEmpty() || classpaths.any { it.holds(root, changed) || it.reaches(root, changed, wiring, reported) }
    }

    private fun named(target: Target, classpath: ModuleClasspath): List<Named> =
        named(
            target.checkout.root.resolve(target.relPath),
            target.content,
            classpath.sources,
            { listings.get(it, ::kotlinIn) },
        ) { host.files.names(it, ::topLevelNames) }
            .take(MAX_SOURCES_BESIDE)
            .mapNotNull { file -> host.files.sourceName(file)?.let { Named(file, it) } }

    private inline fun read(named: List<Named>, otherwise: (Path) -> Nothing): List<LintSource> =
        named.map { file ->
            val content = host.files.source(file.file)?.takeIf { sha256(it) == file.hash } ?: otherwise(file.file)
            LintSource(file.file.toString(), content)
        }

    private fun checked(classpath: ModuleClasspath): Boolean =
        when {
            classpath.facts.kind == SourceKind.TEST_FIXTURES -> !classpath.lint.ignoreTestFixtures
            classpath.facts.kind.tests -> !classpath.lint.ignoreTestSources
            else -> true
        }

    private fun held(directories: List<Path>): String =
        heldResources.get(directories) { roots ->
            val files =
                roots
                    .flatMapIndexed { index, root ->
                        entries(root).flatMap { type -> entries(type).map { "$index/${type.name}/${it.name}" to it } }
                    }
                    .sortedBy { it.first }
            val contents = host.files.identity(files.map { (_, file) -> file.takeIf { it.name.endsWith(XML) } })
            sha256(files.joinToString("|") { it.first } + "#" + contents)
        }

    private fun together(verdicts: List<Verdict>): Verdict =
        verdicts.firstOrNull { it.outcome != Outcome.OK }
            ?: Verdict(
                outcome = Outcome.OK,
                findings = verdicts.flatMap { it.findings }.distinct(),
                note = verdicts.firstNotNullOfOrNull { it.note },
                unchecked = verdicts.firstNotNullOfOrNull { it.unchecked },
                cold = verdicts.any { it.cold },
            )

    private fun unmodeled(target: Target, module: String): Plan.Skip {
        val owner = host.build.wiring(target.checkout).owner(target.relPath)
        val writer = owner?.compile?.writer(MAIN_SOURCES)?.let(owner::named)
        val next = writer?.let { "$it writes it" } ?: "the sync named no task that writes one"
        return Plan.Skip("classpath", "no worktree has built a lint model for $module ($next)", listOfNotNull(writer))
    }

    private inline fun classpaths(
        target: Target,
        kind: Kind,
        module: String,
        groovy: List<Path>,
        otherwise: (Plan) -> Nothing,
    ): List<ModuleClasspath> =
        if (kind == Kind.KOTLIN) {
            host.classpaths(target) { otherwise(it) }.filter(::checked).ifEmpty { otherwise(Plan.NotApplicable) }
        } else {
            listOf(uncompiled(target, module, groovy) { otherwise(it) })
        }

    private inline fun uncompiled(target: Target, module: String, groovy: List<Path>, otherwise: (Plan.Skip) -> Nothing): ModuleClasspath {
        if (module.isEmpty()) {
            otherwise(Plan.Skip("module", "the files of the root project are not ones lint is run on here"))
        }
        if (target.relPath.endsWith(GROOVY_SCRIPT) && groovy.isEmpty()) {
            otherwise(Plan.Skip("tool", "which Groovy the build runs on is not known until the build is synced again", sync = true))
        }
        return host.build.classpath(target.checkout, module, MAIN_SOURCES) ?: otherwise(unmodeled(target, module))
    }

    private fun environment(inputs: Inputs): String =
        if (inputs.kind == Kind.SCRIPT) "${inputs.classpath.identity}:${inputs.kind}" else inputs.classpath.identity

    override fun trim(idle: Duration) {
        tools.askCreated(id) { it.trim(idle) }
        host.scratch.trim()
    }

    override fun release(environments: Collection<String>): Int {
        val closed = tools.askCreated(id) { it.release(environments.toList()) }.sum()
        environments.forEach(host.scratch::release)
        return closed
    }

    override fun kept(): String =
        "${tools.askCreated(id) { it.count() }.sum()} sessions"

    private fun directoryConfigs(target: Target): List<String> =
        generateSequence(target.relPath.substringBeforeLast('/', "")) { it.substringBeforeLast('/', "") }
            .takeWhile { it.isNotEmpty() }
            .map { "$it/lint.xml" }
            .toList()

    private fun analyze(inputs: Inputs): Verdict {
        val named =
            read(inputs.named) {
                val note = CHANGED_BESIDE.format(inputs.target.checkout.root.relativize(it))
                return Verdict(Outcome.FAILED, emptyList(), note, unsettled = true, outrun = true)
            }
        val (reply, prefix) =
            try {
                run(inputs, named)
            } catch (failure: Throwable) {
                (unsteady(inputs) ?: rewritten(inputs))?.let {
                    return rebuilding(it.and("and the run failed: ${failure.toString().lineSequence().first().take(NOTE_LENGTH)}"))
                }
                throw failure
            }
        rewritten(inputs)?.let { return rebuilding(it) }
        if (reply.outcome == ToolOutcome.UNABLE) {
            return unsteady(inputs)?.let { rebuilding(it.and("and lint could not run: ${reply.note}")) }
                ?: Verdict(Outcome.FAILED, emptyList(), reply.note)
        }
        val cold = !reply.reused
        reply.findings.firstOrNull { it.rule == INTERNAL_ERROR }?.let {
            val told = it.message.take(NOTE_LENGTH)
            return unsteady(inputs)?.let { why -> rebuilding(why.and("and lint had an error of its own: $told")) }
                ?: Verdict(Outcome.FAILED, emptyList(), told, cold)
        }
        if (reply.outcome == ToolOutcome.UNSURE) {
            return Verdict(Outcome.DEGRADED, emptyList(), reply.note, cold)
        }
        val findings =
            reply.findings
                .filter {
                    it.rule !in ABOUT_THE_RUN &&
                        (it.severity == "Error" || it.severity == "Fatal") &&
                        it.file.removePrefix(prefix).endsWith(inputs.target.relPath) &&
                        !beyond(inputs, it)
                }
                .map { Finding(id, it.rule, it.message, it.line, it.column) }
        val unsure = if (inputs.kind == Kind.KOTLIN) inputs.classpath.unsure else emptyList()
        val left = reply.note?.let { unchecked -> "$unchecked; ${inputs.task ?: "the module's lint task"} checks them" }
        val note = (unsure + listOfNotNull(left)).joinToString("; ").takeIf { it.isNotEmpty() }
        val rules = listOfNotNull(UNCOMPARED_FINDINGS.takeIf { unsure.isNotEmpty() }) + reply.unchecked
        val unchecked = rules.takeIf { it.isNotEmpty() }?.let { Unchecked(inputs.classpath.module, it, inputs.task) }
        return Verdict(Outcome.OK, findings, note, cold, unchecked = unchecked)
    }

    private fun rewritten(inputs: Inputs): Rewritten? {
        val changed = inputs.classpath.classes.takeIf { inputs.kind != Kind.SCRIPT }?.changed() ?: return null
        host.reread(inputs.target, inputs.classpath)
        return Rewritten("$changed changed", changed)
    }

    private fun unsteady(inputs: Inputs): Rewritten? {
        val classpath = inputs.classpath
        if (inputs.kind != Kind.KOTLIN) {
            return null
        }
        classpath.entries.firstOrNull { !host.files.exists(it) }?.let { return Rewritten("$it is gone", it) }
        host.reread(inputs.target, classpath)
        val now = host.classpaths(inputs.target) { return Rewritten.without(it) }
        return if (now.any { it.stamp == classpath.stamp }) null else Rewritten("the classpath was read again and is another", null)
    }

    private fun beyond(inputs: Inputs, issue: ToolFinding): Boolean {
        if (inputs.kind != Kind.RESOURCE) {
            return false
        }
        val module = inputs.target.checkout.root.resolve(inputs.classpath.module)
        return issue.rule == MISSING_CLASS && declaredInSources(module, issue.message, host.files::exists)
    }

    private fun run(inputs: Inputs, named: List<LintSource>): Pair<ToolReply, String> =
        host.scratch.kept(environment(inputs), inputs.target.relPath, inputs.target.content) { shadow ->
            val target = inputs.target
            val classpath = inputs.classpath
            val root = target.checkout.root
            val config = inputs.config?.let { shadow.mirror(root.resolve(it), it) }
            inputs.around.forEach { shadow.mirror(root.resolve(it), it) }
            val beside = inputs.beside.mapNotNull { shadow.mirror(root.resolve(it), it) }
            if (inputs.kind == Kind.RESOURCE) {
                resourceRoots(target.relPath).forEach { shadow.keep(it, inputs.beside) }
            }
            val report = shadow.root.resolve("lint-report.xml")
            report.deleteIfExists()
            val manifest = inputs.manifest?.let { shadow.write("${classpath.module}/AndroidManifest.xml", it.text) }
            val deferred = inputs.kind == Kind.KOTLIN && classpath.facts.kind != SourceKind.MAIN
            val partial = shadow.root.resolve(PARTIAL_RESULTS).takeIf { deferred }
            val descriptor = shadow.write("lint-project.xml", descriptor(shadow, inputs, manifest, beside, partial))
            val args = mutableListOf("--project", descriptor.toString(), "--xml", report.toString())
            args += listOf("--quiet", "--offline", "--nolines", "--exitcode", "--fullpath", "--cache-dir", lintCache.toString())
            if (config != null) {
                args += listOf("--config", config.toString())
            }
            if (inputs.baseline != null) {
                val slice = host.baselines.slice(inputs.baseline, target.relPath.substringAfterLast('/'), ::lintBaseline)
                args += listOf("--baseline", slice.toString())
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
            val settings =
                LintSettings(
                    args = args,
                    report = report.toString(),
                    empty = host.scratch.empty.toString(),
                    beside = named,
                    checkTestSources = options.checkTestSources,
                    everyResource = inputs.kind == Kind.RESOURCE,
                    manifestUnsure = inputs.manifest?.unsure,
                    sourceSet = if (inputs.kind == Kind.KOTLIN) classpath.facts.kind.name else "",
                    resources = if (inputs.kind == Kind.KOTLIN) classpath.facts.resources.map { it.toString() } else emptyList(),
                    resourcesStamp = inputs.resources,
                    partial = partial?.toString(),
                    backported = classpath.facts.backported.map { it.toString() },
                    folders = lintFolders(inputs.folders, root, shadow.root, shadow.file),
                    model = inputs.model?.toString(),
                    synced = inputs.synced,
                    origin = root.resolve(target.relPath).toString(),
                )
            val request =
                ToolRequest(
                    path = shadow.file.toString(),
                    content = target.content,
                    checkout = root.toString(),
                    environment = environment(inputs),
                    limit = host.limits.sessions,
                    settings = settings,
                )
            tools.ask(id, inputs.toolStamp, inputs.toolClasspath) { it.analyze(request) } to "${shadow.root}/"
        }

    private fun descriptor(shadow: KeptTree, inputs: Inputs, manifest: Path?, beside: List<Path>, partial: Path?): String =
        buildString {
            val classpath = inputs.classpath
            val compiled = inputs.kind == Kind.KOTLIN
            val resolved = inputs.kind != Kind.SCRIPT
            append("<project incomplete=\"true\">\n")
            append("<root dir=\"${escape(shadow.root.toString())}\"/>\n")
            classpath.boot
                .firstOrNull {
                    it.fileName.toString() == "android.jar"
                }
                ?.parent
                ?.parent
                ?.parent
                ?.let { append("<sdk dir=\"${escape(it.toString())}\"/>\n") }
            append(
                "<module name=\"${escape(classpath.module)}\" android=\"${classpath.android}\" library=\"${classpath.library}\"" +
                    " compute_source_roots=\"false\""
            )
            if (classpath.compileTarget.isNotEmpty()) {
                append(" compile-sdk-version=\"${escape(classpath.compileTarget)}\"")
            }
            classpath.facts.desugaring?.let { append(" desugar=\"${escape(it)}\"") }
            partial?.let { append(" partial-results-dir=\"${escape(it.toString())}\"") }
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
                val given = classpath.entries.filter { it !in classpath.facts.withheld }
                given.forEach { append("<classpath jar=\"${escape(it.toString())}\"/>\n") }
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

internal fun lintTask(lint: LintWiring, variant: String): String? {
    val running = lint.variants.filterValues { ran -> ran.any { it.equals(variant, ignoreCase = true) } }
    return running.keys.firstOrNull { it.equals("lint$variant", ignoreCase = true) }
        ?: running.entries.minWithOrNull(compareBy({ it.value.size }, { it.key.length }, { it.key }))?.key
}

internal fun existing(folders: TestFolders, exists: (Path) -> Boolean): TestFolders =
    TestFolders(folders.unit.filter(exists), folders.instrumented.filter(exists), folders.fixtures.filter(exists))

internal fun lintFolders(folders: TestFolders, checkout: Path, tree: Path, file: Path): LintFolders {
    fun answered(directories: List<Path>): List<String> =
        directories
            .flatMap { directory ->
                val kept = tree.resolve(checkout.relativize(directory))
                listOfNotNull(directory, kept.takeIf(file::startsWith))
            }
            .map { it.toString() }
    return LintFolders(answered(folders.unit), answered(folders.instrumented), answered(folders.fixtures))
}

internal fun resourceRoots(relPath: String): List<String> {
    val own = relPath.substringBeforeLast('/').substringBeforeLast('/')
    return listOf(own, "${own.substringBeforeLast('/').substringBeforeLast('/')}/main/res").distinct()
}

internal fun resourcesBeside(root: Path, relPath: String, listed: (Path) -> List<Path> = ::entries): List<String> =
    resourceRoots(relPath)
        .flatMap { resources ->
            listed(root.resolve(resources)).flatMap { type ->
                listed(type).filter { it.name.endsWith(XML) }.map { "$resources/${type.name}/${it.name}" }
            }
        }
        .filter { it != relPath }
        .sorted()

private fun entries(directory: Path): List<Path> =
    runCatching { directory.listDirectoryEntries() }.getOrDefault(emptyList())

internal fun declaredInSources(module: Path, message: String, exists: (Path) -> Boolean): Boolean {
    val parts = CLASS_NAME.find(message)?.groupValues?.get(1)?.split('.', '$').orEmpty()
    val packages = parts.takeWhile { it.firstOrNull()?.isLowerCase() == true }
    val outer = parts.getOrNull(packages.size) ?: return false
    val file = (packages + outer).joinToString("/")
    return entries(module.resolve("src")).any { sourceSet ->
        SOURCE_DIRECTORIES.any { directory -> SOURCE_KINDS.any { exists(sourceSet.resolve("$directory/$file$it")) } }
    }
}

private val SEVERITY_FLAGS = listOf("--fatal" to "FATAL", "--error" to "ERROR", "--warning" to "WARNING", "--info" to "INFORMATIONAL")
private const val INTERNAL_ERROR = "LintError"
private const val GROOVY_SCRIPT = ".gradle"
internal const val XML = ".xml"
private const val CHANGED_BESIDE = "%s, which the file is read beside, was written while the file waited to be analyzed"
private const val UNREPORTED = "the build was synced before a sync reported lint's jars: sync again"
private const val UNRESOLVED = "the build was synced before a sync reported lint's check jars: sync again"

private val ABOUT_THE_RUN = setOf("LintBaseline", "LintBaselineFixed", "ObsoleteLintCustomCheck")

private const val MISSING_CLASS = "MissingClass"
private val CLASS_NAME = Regex("`([\\w.$]+)`")
private val SOURCE_DIRECTORIES = listOf("java", "kotlin")
private val SOURCE_KINDS = listOf(KOTLIN, ".java")

internal const val LINT = "lint"
private const val MANIFEST = "AndroidManifest.xml"

/** The counter for directories lint plans list for Kotlin files or resources during a span of work. */
const val LINT_LISTED = "directories listed for lint"

/** The counter for manifests lint plans generate for modules during a span of work. */
const val LINT_MANIFESTS = "manifests made up for lint"

private const val COST = 50
private const val TOOL_HALF = "analyzer-lint-tool.jar"
private const val PARTIAL_RESULTS = "lint-partial"

internal val PROJECT_SCRIPTS = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")

private const val CATALOG = "gradle/libs.versions.toml"
