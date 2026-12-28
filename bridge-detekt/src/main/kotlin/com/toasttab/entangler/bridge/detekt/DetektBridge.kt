package com.toasttab.entangler.bridge.detekt

import com.intellij.mock.MockProject
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.util.PsiTreeUtil
import com.toasttab.entangler.bridge.EventThread
import com.toasttab.entangler.bridge.Leftovers
import com.toasttab.entangler.bridge.Place
import com.toasttab.entangler.bridge.Places
import com.toasttab.entangler.bridge.RebuiltJars
import com.toasttab.entangler.bridge.kotlinFile
import com.toasttab.entangler.bridge.protocol.CompileError
import com.toasttab.entangler.bridge.protocol.DetektIssue
import com.toasttab.entangler.bridge.protocol.DetektProtocol
import com.toasttab.entangler.bridge.protocol.DetektReply
import com.toasttab.entangler.bridge.protocol.DetektRequest
import com.toasttab.entangler.bridge.protocol.DetektSource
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
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.components.collectDiagnostics
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinCompilerPluginsProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.session.analyze
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.diagnostics.DiagnosticUtils.getLineAndColumnRangeInPsiFile
import org.jetbrains.kotlin.psi.KtFile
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
 * A bridge to detekt that analyzes in-memory files and reuses compiler sessions across requests. A setup without type resolution
 * can handle concurrent requests. With type resolution, each setup handles one request at a time.
 *
 * A function in both another source file in the request and the compiled classes can resolve twice. If a file fails to compile
 * with the other source files in the request, the bridge retries it against the classpath alone and uses the retry result if it
 * compiles.
 *
 * Each request identifies a setup by its configuration, plugins and classpath. The first request loads the rules and creates the
 * compiler session. Later requests add only their files. Detekt runs the rules, applies suppressions and path filters, and matches
 * findings against the baseline.
 */
class DetektBridge :
    DetektProtocol,
    AutoCloseable {
    private val lightSlots = Places(InstantSource.system(), ::dispose)
    private val fullSlots = Places(InstantSource.system(), ::dispose)
    private val pluginLoaders = ConcurrentHashMap<String, PluginLoader>()

    init {
        EventThread.retire()
    }

    override fun trim(full: Boolean, idle: Duration): Int =
        slots(full).trim(idle)

    override fun release(full: Boolean, setups: List<String>): Int =
        slots(full).release(setups)

    override fun count(full: Boolean): Int =
        slots(full).all().count { it.holds() }

    override fun close() {
        lightSlots.close()
        fullSlots.close()
    }

    private fun slots(full: Boolean): Places<Slot> =
        if (full) fullSlots else lightSlots

    override fun analyze(request: DetektRequest): DetektReply {
        val slots = slots(request.full)
        val slot = slots.enter(request.setup) { Slot(request.setup) }
        val turn = slot.turn.takeIf { request.full }
        turn?.lock()
        try {
            return try {
                answer(slot, request)
            } catch (failure: Throwable) {
                if (slot.unplugged || !request.full || request.compiler.plugins.isEmpty() || !request.compiler.pluginsWhole) {
                    throw failure
                }
                unplugged(slot, request, failure)
            }
        } catch (failure: Throwable) {
            if (turn == null) {
                slots.drop(slot)
            } else {
                dispose(slot)
            }
            throw failure
        } finally {
            turn?.unlock()
            slots.leave(slot, request.limit)
        }
    }

    private fun unplugged(slot: Slot, request: DetektRequest, failure: Throwable): DetektReply {
        dispose(slot)
        slot.unplugged = true
        try {
            return answer(slot, request)
        } catch (_: Throwable) {
            slot.unplugged = false
            throw failure
        }
    }

    private fun answer(slot: Slot, request: DetektRequest): DetektReply {
        var reused = true
        val setup =
            slot.setup {
                reused = false
                create(request, !slot.unplugged)
            }
        val target = setup.file(request.relPath, request.content, request.beside)
        val errors = mutableListOf<CompileError>()
        var issues = if (request.full) typed(setup, target, errors, request.errorsOnly) else setup.run(target)
        if (errors.isNotEmpty() && request.beside.isNotEmpty()) {
            val alone = mutableListOf<CompileError>()
            val against = typed(setup, setup.file(request.relPath, request.content, emptyList()), alone, request.errorsOnly)
            if (alone.isEmpty()) {
                errors.clear()
                issues = against
            }
        }
        val kept = request.baseline?.let { BaselineResultMapping().filterByBaseline(Path.of(it), issues) } ?: issues
        return DetektReply(kept.filter { it.severity.name == ERROR && it.suppressReasons.isEmpty() }.map(::describe), errors, reused)
    }

    private fun typed(setup: Setup, target: KtFile, errors: MutableList<CompileError>, errorsOnly: Boolean): List<Issue> {
        PsiTreeUtil.findChildOfType(target, PsiErrorElement::class.java)?.let {
            errors += error(it, it.errorDescription, CompileError.SYNTAX)
            return emptyList()
        }
        try {
            return analyze(target) {
                target.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS).filter {
                    it.severity == KaSeverity.ERROR &&
                        it.factoryName !in ONE_FILE_ERRORS &&
                        !setup.excuses(it.factoryName)
                }.forEach { errors += error(it.psi, it.defaultMessage, it.factoryName) }
                if (errors.isEmpty() && !errorsOnly) setup.run(target) else emptyList()
            }
        } finally {
            setup.forget()
        }
    }

    private fun error(element: PsiElement, message: String, kind: String): CompileError {
        val start = getLineAndColumnRangeInPsiFile(element.containingFile, element.textRange).start
        return CompileError(start.line, start.column, message, kind)
    }

    private fun create(request: DetektRequest, plugged: Boolean): Setup {
        val plugins = plugins(request)
        try {
            RebuiltJars.forget(request.classpath)
            return Setup(request, plugins, plugged)
        } catch (failure: Throwable) {
            forget(plugins)
            throw failure
        }
    }

    private fun plugins(request: DetektRequest): PluginLoader? {
        val jars = request.plugins
        if (jars.isEmpty()) {
            return null
        }
        return pluginLoaders.compute(request.pluginsName) { name, loader ->
            (
                loader ?: PluginLoader(
                    name,
                    URLClassLoader(
                        jars.map {
                            Path.of(it).toUri().toURL()
                        }.toTypedArray(),
                        javaClass.classLoader
                    )
                )
                ).also { it.users.incrementAndGet() }
        }
    }

    private fun dispose(slot: Slot) {
        val setup = slot.take() ?: return
        try {
            setup.close()
        } finally {
            forget(setup.plugins)
        }
    }

    private fun forget(plugins: PluginLoader?) {
        if (plugins == null) {
            return
        }
        var unused = false
        pluginLoaders.computeIfPresent(plugins.name) { _, loader ->
            unused = loader.users.decrementAndGet() == 0
            loader.takeUnless { unused }
        }
        if (unused) {
            plugins.loader.close()
        }
    }

    private fun describe(issue: Issue): DetektIssue =
        DetektIssue(issue.ruleInstance.id, issue.message, issue.location.source.line, issue.location.source.column)
}

/**
 * Update [users] only inside the map's `compute` or `computeIfPresent` for [name]. Otherwise the last release can remove a loader while another
 * setup acquires it.
 */
private class PluginLoader(
    val name: String,
    val loader: URLClassLoader
) {
    val users = AtomicInteger()
}

private class Slot(
    key: String
) : Place(key) {
    val turn = ReentrantLock(true)
    private val changing = ReentrantLock()
    private var setup: Setup? = null

    /** Hold [turn] when reading or changing this flag. A plugin failure affects later requests that rebuild the same setup. */
    var unplugged = false

    fun setup(create: () -> Setup): Setup =
        changing.withLock { setup ?: create().also { setup = it } }

    fun take(): Setup? =
        changing.withLock { setup.also { setup = null } }

    fun holds(): Boolean =
        changing.withLock { setup != null }
}

@OptIn(KaPlatformInterface::class)
private class Setup(
    request: DetektRequest,
    val plugins: PluginLoader?,
    plugged: Boolean
) : AutoCloseable {
    private val base = Path.of(request.basePath)
    private val mode = if (request.full) AnalysisMode.Full else AnalysisMode.Light
    private val settings: ProcessingSettings
    private val rules: List<RuleDescriptor>
    private val module: KaSourceModule
    private val compilerPlugins: CompilerPlugins?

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
            compilerPlugins =
                if (request.full && compiler.plugins.isNotEmpty()) {
                    val configuration = environment.javaClass.getDeclaredField("configuration").apply { isAccessible = true }.get(environment)
                    CompilerPlugins(
                        compiler.plugins,
                        compiler.pluginOptions,
                        configuration as CompilerConfiguration,
                        plugged && compiler.pluginsWhole
                    )
                } else {
                    null
                }
            compilerPlugins?.let { (module.project as MockProject).registerService(KotlinCompilerPluginsProvider::class.java, it) }
        } catch (failure: Throwable) {
            settings.close()
            throw failure
        }
    }

    fun file(relPath: String, content: String, beside: List<DetektSource>): KtFile =
        kotlinFile(module, base.resolve(relPath), content, beside.associate { base.resolve(it.relPath) to it.content })

    /**
     * Call only between requests on a setup that serves one request at a time. Clearing its caches also
     * affects any other request still running.
     */
    fun forget() {
        Leftovers.clear(module.project)
    }

    fun run(file: KtFile): List<Issue> =
        Analyzer(settings, rules, emptyList(), mode).run(listOf(file))

    fun excuses(kind: String): Boolean =
        compilerPlugins?.excuses(kind) == true

    override fun close() {
        try {
            settings.close()
        } finally {
            compilerPlugins?.close()
        }
    }
}

private val WORKAROUND_CONFIGURATION =
    Class.forName("dev.detekt.core.tooling.ProcessingSpecSettingsBridgeKt")
        .getDeclaredMethod("workaroundConfiguration", ProcessingSpec::class.java, Config::class.java)
        .apply { isAccessible = true }

private val ENVIRONMENT =
    ProcessingSettings::class.java.getDeclaredField("environmentAware").apply { isAccessible = true }

/** Analyzing one file against its module's compiled classes can make a sealed class and its subclass appear to belong to different modules. */
private val ONE_FILE_ERRORS = setOf("SEALED_INHERITOR_IN_DIFFERENT_MODULE")

private const val ERROR = "Error"
