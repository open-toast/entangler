package com.toasttab.entangler.bridge.detekt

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
import org.jetbrains.kotlin.analysis.api.components.KaDiagnosticCheckerFilter
import org.jetbrains.kotlin.analysis.api.components.collectDiagnostics
import org.jetbrains.kotlin.analysis.api.diagnostics.KaSeverity
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KaDanglingFileModuleImpl
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileResolutionMode
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.projectStructure.explicitModule
import org.jetbrains.kotlin.analysis.api.session.analyze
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

    override fun trim(full: Boolean, idle: Duration, keep: Int): Int =
        slots(full).trim(idle, keep)

    override fun count(full: Boolean): Int =
        slots(full).all().size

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
            var reused = true
            val setup =
                slot.setup {
                    reused = false
                    create(request)
                }
            val target = setup.file(request.relPath, request.content)
            val errors = mutableListOf<CompileError>()
            val issues = if (setup.full) typed(setup, target, errors) else setup.run(target)
            val kept = request.baseline?.let { BaselineResultMapping().filterByBaseline(Path.of(it), issues) } ?: issues
            return DetektReply(kept.map(::describe), errors, reused)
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

    private fun typed(setup: Setup, target: KtFile, errors: MutableList<CompileError>): List<Issue> {
        PsiTreeUtil.findChildOfType(target, PsiErrorElement::class.java)?.let {
            errors += error(it, it.errorDescription)
            return emptyList()
        }
        try {
            return analyze(target) {
                target.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS).filter {
                    it.severity == KaSeverity.ERROR &&
                        it.factoryName !in ONE_FILE_ERRORS
                }.forEach { errors += error(it.psi, it.defaultMessage) }
                if (errors.isEmpty()) setup.run(target) else emptyList()
            }
        } finally {
            setup.forget()
        }
    }

    private fun error(element: PsiElement, message: String): CompileError {
        val start = getLineAndColumnRangeInPsiFile(element.containingFile, element.textRange).start
        return CompileError(start.line, start.column, message)
    }

    private fun create(request: DetektRequest): Setup {
        val plugins = plugins(request)
        try {
            RebuiltJars.forget(request.classpath)
            return Setup(request, plugins)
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
        DetektIssue(
            issue.ruleInstance.id,
            issue.message,
            issue.location.source.line,
            issue.location.source.column,
            issue.severity.name,
            issue.suppressReasons.isNotEmpty(),
        )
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

    fun setup(create: () -> Setup): Setup =
        changing.withLock { setup ?: create().also { setup = it } }

    fun take(): Setup? =
        changing.withLock { setup.also { setup = null } }
}

private class Setup(
    request: DetektRequest,
    val plugins: PluginLoader?
) : AutoCloseable {
    val full = request.full
    private val base = Path.of(request.basePath)
    private val mode = if (full) AnalysisMode.Full else AnalysisMode.Light
    private val settings: ProcessingSettings
    private val rules: List<RuleDescriptor>
    private val module: KaSourceModule

    init {
        val friends = request.friends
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
                    classpath = request.classpath.map(Path::of)
                    freeCompilerArgs = if (friends.isEmpty()) emptyList() else listOf("-Xfriend-paths=${friends.joinToString(",")}")
                }
            }
        val config = WORKAROUND_CONFIGURATION.invoke(null, spec, spec.loadConfiguration()) as Config
        settings = ProcessingSettings(spec, config, PerformanceMonitor())
        try {
            checkConfiguration(settings, spec.getDefaultConfiguration())
            rules = getRules(mode, settings.createRuleProviders(), settings.config, settings::debug).filter { it.ruleInstance.active }
            val environment = ENVIRONMENT.get(settings)
            module = environment.javaClass.getDeclaredField("sourceModule").apply { isAccessible = true }.get(environment) as KaSourceModule
        } catch (failure: Throwable) {
            settings.close()
            throw failure
        }
    }

    @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
    fun file(relPath: String, content: String): KtFile =
        kotlinFile(module.project, base.resolve(relPath), content).also {
            it.explicitModule = KaDanglingFileModuleImpl(listOf(it), module, KaDanglingFileResolutionMode.PREFER_SELF)
        }

    /**
     * Call only between requests on a setup that serves one request at a time. Clearing its caches also
     * affects any other request still running.
     */
    fun forget() {
        Leftovers.clear(module.project)
    }

    fun run(file: KtFile): List<Issue> =
        Analyzer(settings, rules, emptyList(), mode).run(listOf(file))

    override fun close() {
        settings.close()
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
