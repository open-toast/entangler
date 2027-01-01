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

package com.toasttab.entangler.analyzer.detekt.tool

import com.intellij.mock.MockProject
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import com.toasttab.entangler.analyzer.api.tool.CompileError
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.detekt.settings.UNRESOLVED_REFERENCE
import com.toasttab.entangler.analyzer.shared.Copy
import com.toasttab.entangler.analyzer.shared.EventThread
import com.toasttab.entangler.analyzer.shared.Learned
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.ParsedFiles
import com.toasttab.entangler.analyzer.shared.Place
import com.toasttab.entangler.analyzer.shared.Places
import com.toasttab.entangler.analyzer.shared.PlatformEnd
import com.toasttab.entangler.analyzer.shared.RebuiltJars
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.Warnings
import com.toasttab.entangler.analyzer.shared.copies
import com.toasttab.entangler.analyzer.shared.kotlinFile
import com.toasttab.entangler.analyzer.shared.telling
import com.toasttab.entangler.analyzer.shared.unread
import dev.detekt.api.Config
import dev.detekt.api.Issue
import dev.detekt.core.Analyzer
import dev.detekt.core.ProcessingSettings
import dev.detekt.core.RuleDescriptor
import dev.detekt.core.baseline.BaselineResultMapping
import dev.detekt.core.config.validation.checkConfiguration
import dev.detekt.core.getRules
import dev.detekt.core.rules.createRuleProviders
import dev.detekt.core.tooling.getDefaultConfiguration
import dev.detekt.core.tooling.loadConfiguration
import dev.detekt.core.util.PerformanceMonitor
import dev.detekt.tooling.api.AnalysisMode
import dev.detekt.tooling.api.spec.ProcessingSpec
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.KaSession
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.components.collectDiagnostics
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaLibraryModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.projectStructure.explicitModule
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.analysis.api.symbols.markers.KaDeclarationContainerSymbol
import org.jetbrains.kotlin.analysis.api.types.KaClassType
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.KotlinCompilerVersion
import org.jetbrains.kotlin.diagnostics.DiagnosticUtils.getLineAndColumnRangeInPsiFile
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtFile
import java.io.File
import java.io.Writer
import java.net.URLClassLoader
import java.nio.file.Path
import java.time.Duration
import java.time.InstantSource
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A detekt analyzer that checks files in memory and reuses analysis sessions across requests. Calls can overlap. Each setup
 * handles requests concurrently without type resolution and one at a time with type resolution.
 *
 * Files from other source sets can compile differently here than in their own compile tasks. If a file fails to compile with
 * all the supplied sources, the analyzer retries with only the detekt task's sources and the classes from the last build. Both
 * attempts read the task's own files as source and hide compiled copies of their top-level declarations.
 *
 * If the retry succeeds, the reply contains the retry result and lists the original errors separately so the caller can
 * account for stale classes.
 *
 * @param clock supplies the timestamp for each use of a setup
 * @param leftovers cleans up after requests that use type resolution. The setup closes if cleanup fails.
 * @param warnings prints each compiler warning once
 * @param telling whether the compiler can identify which copy of a declaration a call resolved to
 * @param parsed receives the path of each file parsed alongside the requested file
 * @param hiding uses the setup's libraries and classpath to create a filter that hides compiled copies
 * @param unused IDs of plugins from the compile task that the analyzer never loads
 */
class DetektTool internal constructor(
    clock: InstantSource,
    private val leftovers: Leftovers,
    private val warnings: Warnings,
    private val telling: Boolean,
    private val parsed: (Path) -> Unit,
    private val hiding: (List<Any>, List<String>) -> Superseded,
    private val unused: Set<String>,
) : ToolHalf<DetektSettings>,
    AutoCloseable {
    internal constructor(
        clock: InstantSource,
        leftovers: Leftovers,
        warnings: Warnings,
        telling: Boolean,
        parsed: (Path) -> Unit,
        hiding: (List<Any>, List<String>) -> Superseded,
    ) : this(clock, leftovers, warnings, telling, parsed, hiding, UNUSED)

    constructor() : this(InstantSource.system(), Leftovers.KNOWN, Warnings(System.err::println), telling(), {}, ::Superseded)

    private companion object {
        init {
            EventThread.retire()
        }
    }

    private val pluginLoaders = ConcurrentHashMap<String, PluginLoader>()
    private val compilerLoaders = ConcurrentHashMap<String, PluginLoader>()
    private val lightSlots = Places(clock, ::dispose)
    private val fullSlots = Places(clock, ::dispose)

    init {
        PlatformEnd.opened()
    }

    override fun trim(idle: Duration): Int =
        lightSlots.trim(idle) + fullSlots.trim(idle)

    override fun release(environments: List<String>): Int =
        lightSlots.release(environments) + fullSlots.release(environments)

    override fun count(): Int =
        (lightSlots.all() + fullSlots.all()).count { it.holds() }

    override fun close() {
        lightSlots.close()
        fullSlots.close()
        PlatformEnd.closed()
    }

    override fun analyze(request: ToolRequest<DetektSettings>): ToolReply {
        val settings = request.settings
        val slots = if (settings.full) fullSlots else lightSlots
        val slot = slots.enter(request.environment) { Slot(request.environment) }
        slot.turn.lock()
        try {
            return try {
                answer(slot, request)
            } catch (failure: Throwable) {
                if (slot.unplugged != null || !settings.full || settings.compiler.plugins.isEmpty() || !settings.compiler.pluginsWhole) {
                    throw failure
                }
                unplugged(slot, request, failure)
            }
        } catch (failure: Throwable) {
            dispose(slot)
            throw failure
        } finally {
            slot.turn.unlock()
            slots.leave(slot, request.limit)
        }
    }

    private fun unplugged(slot: Slot, request: ToolRequest<DetektSettings>, failure: Throwable): ToolReply {
        dispose(slot)
        slot.unplugged = "a request failed with the compile task's plugins loaded: ${said(failure)}"
        try {
            return answer(slot, request)
        } catch (_: Throwable) {
            slot.unplugged = null
            throw failure
        }
    }

    private fun answer(slot: Slot, request: ToolRequest<DetektSettings>): ToolReply {
        val read = built(slot, request, request.settings.beside)
        if (!read.elsewhere) {
            return read.reply
        }
        val alone = built(slot, request, emptyList()).reply
        if (alone.outcome == ToolOutcome.TOLD && alone.errors.isNotEmpty()) {
            return read.reply
        }
        return ToolReply(
            alone.outcome,
            alone.note,
            alone.findings,
            alone.errors,
            alone.rewrite,
            false,
            alone.unchecked,
            alone.doubt,
            read.reply.errors,
        )
    }

    /**
     * Keep every setup build inside `RebuiltJars.fresh`, including the first. Otherwise another thread can clear the shared
     * jar cache during setup.
     */
    private fun built(slot: Slot, request: ToolRequest<DetektSettings>, beside: List<DetektSource>): Read {
        if (slot.holds()) {
            reply(slot, request, beside, false)?.let { return it }
        }
        repeat(BUILDS - 1) {
            RebuiltJars.fresh(request.settings.classpath, warnings) { reply(slot, request, beside, false) }?.let { built -> return built }
        }
        return RebuiltJars.fresh(request.settings.classpath, warnings) { checkNotNull(reply(slot, request, beside, true)) }
    }

    private fun reply(slot: Slot, request: ToolRequest<DetektSettings>, beside: List<DetektSource>, last: Boolean): Read? {
        val settings = request.settings
        val relPath = Path.of(request.checkout).relativize(Path.of(request.path)).toString()
        var reused = true
        val created = {
            slot.setup {
                reused = false
                create(request, slot.unplugged)
            }
        }
        val sources = settings.own + DetektSource(relPath, request.content)
        val setup = created()
        val kept = slot.learned.of((sources + beside).map { setup.path(it.relPath) }) + settings.withheld
        if (!setup.reads(sources, kept)) {
            dispose(slot)
            return null
        }
        val target = setup.file(relPath, request.content, settings.own + beside)
        val errors = mutableListOf<CompileError>()
        val won = mutableSetOf<Copy>()
        var issues = if (settings.full) typed(setup, target, errors, settings, won) else setup.run(target)
        val apart = mutableListOf<CompileError>()
        val elsewhere =
            won.isEmpty() &&
                errors.isNotEmpty() &&
                beside.isNotEmpty() &&
                slot.learned.of(sources.map { setup.path(it.relPath) }) + settings.withheld != kept
        if (won.isEmpty() && errors.isNotEmpty() && beside.isNotEmpty() && !elsewhere) {
            val alone = mutableListOf<CompileError>()
            val against = typed(setup, setup.file(relPath, request.content, settings.own), alone, settings, won)
            if (alone.isEmpty()) {
                apart += errors
                errors.clear()
                issues = against
            }
        }
        if (won.isNotEmpty()) {
            dispose(slot)
            if (last || setup.unhidden != null) {
                return Read(ToolReply(ToolOutcome.UNSURE, copied(setup, won), emptyList(), emptyList(), null, reused), false)
            }
            slot.learned.learn(won)
            return null
        }
        val unbaselined = settings.baseline?.let { BaselineResultMapping().filterByBaseline(Path.of(it), issues) } ?: issues
        val findings = unbaselined.filter { it.severity.name == ERROR && it.suppressReasons.isEmpty() }.map { describe(it, request.path) }
        if (!setup.released) {
            dispose(slot)
        }
        val unhidden = setup.unhidden
        val absent = setup.absent
        val told =
            ToolReply(
                ToolOutcome.TOLD,
                (listOfNotNull(unhidden) + absent.map { it.said }).joinToString("; ").ifEmpty { null },
                findings,
                errors,
                null,
                reused,
                listOfNotNull(COPIES.takeIf { unhidden != null }) + absent.map { "compiler errors of ${it.plugin}" },
                absent.filter { it.kinds == null }.joinToString("; ") { it.said }.ifEmpty { null },
                apart,
            )
        return Read(told, elsewhere)
    }

    private fun typed(
        setup: Setup,
        target: KtFile,
        errors: MutableList<CompileError>,
        settings: DetektSettings,
        won: MutableSet<Copy>,
    ): List<Issue> {
        PsiTreeUtil.findChildOfType(target, PsiErrorElement::class.java)?.let {
            errors += error(it, it.errorDescription, CompileError.SYNTAX, false)
            return emptyList()
        }
        val library = { message: String ->
            settings.sought && UNRESOLVED.find(message)?.groupValues?.get(1)?.let { setup.libraries.declares(target, it) } == true
        }
        try {
            return analyze(target) {
                target
                    .collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS)
                    .filter {
                        it.severity == KaSeverity.ERROR &&
                            it.factoryName !in ONE_FILE_ERRORS &&
                            !setup.excuses(it.factoryName)
                    }
                    .forEach {
                        val declared =
                            library(it.defaultMessage) || (settings.sought && inherits(contextOf<KaSession>(), it.psi, it.defaultMessage))
                        errors += error(it.psi, it.defaultMessage, it.factoryName, declared)
                    }
                won += copies(contextOf<KaSession>(), target, setup.sources(target))
                if (won.isEmpty() && errors.isEmpty() && !settings.errorsOnly) setup.run(target) else emptyList()
            }
        } finally {
            setup.forget()
        }
    }

    private fun inherits(session: KaSession, element: PsiElement, message: String): Boolean {
        val name = UNRESOLVED.find(message)?.groupValues?.get(1)?.takeIf(Name::isValidIdentifier)?.let(Name::identifier) ?: return false
        return with(session) {
            generateSequence(element) { it.parent }
                .filterIsInstance<KtClassOrObject>()
                .flatMap { it.classSymbol?.superTypes.orEmpty() }
                .mapNotNull { (it as? KaClassType)?.symbol as? KaDeclarationContainerSymbol }
                .flatMap { listOf(it.memberScope, it.staticMemberScope) }
                .any { it.callables(name).any() || it.classifiers(name).any() }
        }
    }

    private fun copied(setup: Setup, won: Set<Copy>): String {
        val first = won.minWith(compareBy({ it.source }, { it.held }))
        return "the compiler read ${first.held}, a compiled copy of ${setup.shown(first.source)}, in place of the file, " +
            "and it could not be kept from the classpath"
    }

    private fun error(element: PsiElement, message: String, kind: String, library: Boolean): CompileError {
        val start = getLineAndColumnRangeInPsiFile(element.containingFile, element.textRange).start
        return CompileError(start.line, start.column, message, kind, library)
    }

    private fun create(request: ToolRequest<DetektSettings>, unplugged: String?): Setup {
        val settings = request.settings
        val compiler = settings.compiler
        val plugins =
            if (settings.plugins.isEmpty()) {
                null
            } else {
                shared(pluginLoaders, settings.pluginsName) {
                    URLClassLoader(settings.plugins.map { Path.of(it).toUri().toURL() }.toTypedArray(), javaClass.classLoader)
                }
            }
        val compiling =
            if (settings.full && (compiler.plugins.isNotEmpty() || !compiler.pluginsWhole)) {
                shared(compilerLoaders, compiler.plugins.joinToString("|", transform = ::written)) { CompilerPluginLoader(compiler.plugins) }
            } else {
                null
            }
        try {
            return Setup(settings, request.checkout, plugins, compiling, unplugged, leftovers, telling, parsed, hiding, unused)
        } catch (failure: Throwable) {
            forget(pluginLoaders, plugins)
            forget(compilerLoaders, compiling)
            throw failure
        }
    }

    private fun written(jar: String): String {
        val file = File(jar)
        return "$jar:${file.length()}:${file.lastModified()}"
    }

    private fun shared(loaders: ConcurrentHashMap<String, PluginLoader>, name: String, load: () -> URLClassLoader): PluginLoader? =
        loaders.compute(name) { _, loader -> (loader ?: PluginLoader(name, load())).also { it.users.incrementAndGet() } }

    private fun dispose(slot: Slot) {
        val setup = slot.take() ?: return
        try {
            setup.close()
        } finally {
            forget(pluginLoaders, setup.plugins)
            forget(compilerLoaders, setup.compiling)
        }
    }

    private fun forget(loaders: ConcurrentHashMap<String, PluginLoader>, plugins: PluginLoader?) {
        if (plugins == null) {
            return
        }
        var unused = false
        loaders.computeIfPresent(plugins.name) { _, loader ->
            unused = loader.users.decrementAndGet() == 0
            loader.takeUnless { unused }
        }
        if (unused) {
            plugins.loader.close()
        }
    }

    private fun describe(issue: Issue, file: String): ToolFinding =
        ToolFinding(issue.ruleInstance.id, issue.message, file, issue.location.source.line, issue.location.source.column, ERROR)
}

/**
 * Change [users] only inside the map's `compute` or `computeIfPresent` for [name]. Otherwise the last user can
 * remove the loader while another setup acquires it.
 */
private class PluginLoader(
    val name: String,
    val loader: URLClassLoader
) {
    val users = AtomicInteger()
}

private class Read(
    val reply: ToolReply,
    val elsewhere: Boolean,
)

private class Slot(
    key: String
) : Place(key) {
    val turn = ReentrantLock(true)
    private val changing = ReentrantLock()
    private var setup: Setup? = null

    /**
     * Hold [turn] for both reads and writes. Requests share this slot, and later rebuilds must keep compiler plugins disabled after a
     * failure with them loaded.
     */
    var unplugged: String? = null

    val learned = Learned()

    fun setup(create: () -> Setup): Setup =
        changing.withLock { setup ?: create().also { setup = it } }

    fun take(): Setup? =
        changing.withLock { setup.also { setup = null } }

    fun holds(): Boolean =
        changing.withLock { setup != null }
}

@OptIn(KaPlatformInterface::class)
private class Setup(
    request: DetektSettings,
    checkout: String,
    val plugins: PluginLoader?,
    val compiling: PluginLoader?,
    unplugged: String?,
    private val leftovers: Leftovers,
    telling: Boolean,
    parsed: (Path) -> Unit,
    hiding: (List<Any>, List<String>) -> Superseded,
    unused: Set<String>,
) : AutoCloseable {
    var released = true
        private set

    private val base = Path.of(checkout)
    private val mode = if (request.full) AnalysisMode.Full else AnalysisMode.Light
    private val settings: ProcessingSettings
    private val rules: List<RuleDescriptor>
    private val module: KaSourceModule
    private val compilerPlugins: CompilerPlugins?
    private val superseded: Superseded?
    private val facades = Facades()
    private val parsed = ParsedFiles(parsed)

    val unhidden: String?

    val absent: List<Absent>

    val libraries = Libraries(request.classpath)

    init {
        val friends = request.friends
        val compiler = request.compiler
        val ruleLoader = plugins?.loader
        val spec =
            ProcessingSpec {
                logging {
                    outputChannel = Writer.nullWriter()
                    errorChannel = Writer.nullWriter()
                }
                project {
                    basePath = base
                    analysisMode = mode
                }
                config {
                    useDefaultConfig = request.buildUponDefaultConfig
                    configPaths = request.configs.map(Path::of)
                }
                extensions {
                    if (ruleLoader != null) {
                        fromClassloader { ruleLoader }
                    }
                }
                compiler {
                    request.jvmTarget?.let { jvmTarget = it }
                    languageVersion = compiler.languageVersion
                    apiVersion = compiler.apiVersion
                    classpath = request.classpath.map(Path::of)
                    freeCompilerArgs =
                        compiler.arguments + if (friends.isEmpty()) emptyList() else listOf("-Xfriend-paths=${friends.joinToString(",")}")
                }
            }
        val config = WORKAROUND_CONFIGURATION.invoke(null, spec, spec.loadConfiguration()) as Config
        settings = ProcessingSettings(spec, config, PerformanceMonitor())
        try {
            checkConfiguration(settings, spec.getDefaultConfiguration())
            rules = getRules(mode, settings.createRuleProviders(), settings.config, settings::debug).filter { it.ruleInstance.active }
            val environment = ENVIRONMENT.get(settings)
            module = environment.javaClass.getDeclaredField("sourceModule").apply { isAccessible = true }.get(environment) as KaSourceModule
            val libraries = module.directRegularDependencies.filterIsInstance<KaLibraryModule>()
            superseded = if (request.full) hiding(libraries, request.classpath) else null
            unread(request.classpath, libraries.map { it.contentScope })?.let {
                RebuiltJars.reread()
                error(it)
            }
            unhidden = UNHIDDEN.takeIf { superseded != null && (superseded.blind || !telling) }
            compilerPlugins =
                if (compiling != null) {
                    val configuration = environment.javaClass.getDeclaredField("configuration").apply { isAccessible = true }.get(environment)
                    CompilerPlugins(
                        compiler.plugins,
                        compiling.loader,
                        compiler.pluginOptions,
                        configuration as CompilerConfiguration,
                        unplugged,
                        compiler.pluginsWhole,
                        unused,
                        unhidden == null,
                    )
                } else {
                    null
                }
            absent = compilerPlugins?.absent.orEmpty()
            compilerPlugins?.let { (module.project as MockProject).registerService(KotlinCompilerPluginsProvider::class.java, it) }
        } catch (failure: Throwable) {
            settings.close()
            throw failure
        }
    }

    fun file(relPath: String, content: String, beside: List<DetektSource>): KtFile =
        kotlinFile(module, base.resolve(relPath), content, beside.associate { base.resolve(it.relPath) to it.content }, parsed)

    fun reads(sources: List<DetektSource>, copies: Set<String>): Boolean =
        superseded?.read(facades.of(sources), copies) != false

    fun path(relPath: String): String =
        base.resolve(relPath).toString()

    fun shown(path: String): String =
        base.relativize(Path.of(path)).toString()

    @OptIn(KaExperimentalApi::class)
    fun sources(target: KtFile): List<KtFile> =
        (target.explicitModule as? KaDanglingFileModule)?.files ?: listOf(target)

    fun forget() {
        released = leftovers.clear(module.project) && released
    }

    fun run(file: KtFile): List<Issue> =
        Analyzer(settings, rules, emptyList(), mode).run(listOf(file))

    fun excuses(kind: String): Boolean =
        absent.any { it.kinds?.contains(kind) == true }

    override fun close() {
        try {
            settings.close()
        } finally {
            compilerPlugins?.close()
        }
    }
}

private val WORKAROUND_CONFIGURATION =
    Class
        .forName("dev.detekt.core.tooling.ProcessingSpecSettingsBridgeKt")
        .getDeclaredMethod("workaroundConfiguration", ProcessingSpec::class.java, Config::class.java)
        .apply { isAccessible = true }

private val ENVIRONMENT =
    ProcessingSettings::class.java.getDeclaredField("environmentAware").apply { isAccessible = true }

/** Analyzing one file against its module's compiled classes can make a sealed class and its subclass appear to belong to different modules. */
private val ONE_FILE_ERRORS = setOf("SEALED_INHERITOR_IN_DIFFERENT_MODULE")

private val UNRESOLVED = Regex(UNRESOLVED_REFERENCE)
private const val ERROR = "Error"

private const val BUILDS = 3
private const val COPIES = "findings that depend on a call resolving to a file its detekt task reads and not to the file's compiled copy"
private val UNHIDDEN =
    "the Kotlin compiler ${KotlinCompilerVersion.VERSION} keeps what its libraries are searched through in a way that is not known here"
