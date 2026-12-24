package com.toasttab.entangler.bridge.detekt

import com.intellij.openapi.util.text.StringUtilRt
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.impl.PsiFileFactoryImpl
import com.intellij.testFramework.LightVirtualFile
import com.toasttab.entangler.bridge.EventThread
import com.toasttab.entangler.bridge.Leftovers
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
import org.jetbrains.kotlin.idea.KotlinFileType
import org.jetbrains.kotlin.idea.KotlinLanguage
import org.jetbrains.kotlin.psi.KtFile
import java.net.URLClassLoader
import java.nio.file.Path
import java.util.concurrent.locks.ReentrantLock
import java.util.function.Function
import kotlin.concurrent.withLock

/**
 * A detekt bridge that analyzes in-memory files and reuses compiler sessions across requests. Calls can overlap. Send only one
 * request at a time to each setup with type resolution. Setups without type resolution can handle concurrent requests.
 *
 * Each request identifies a setup by configuration, plugin set and classpath. The first request loads the rules and builds the
 * compiler session. Later requests add only their own files. Detekt runs the rules and handles suppression, path filters and
 * baseline matching.
 *
 * The request contains `setup`, `limit` (number of setups of this kind to keep), `full`, `basePath`, `configs`,
 * `buildUponDefaultConfig`, `plugins` (rule jars), `pluginsName` (identifier for their contents), `classpath`, `friends`,
 * `jvmTarget`, `relPath`, `content`, `context` (relative path and content pairs for files the analyzed file may reference) and
 * `baseline`.
 *
 * The reply contains `issues` (rule, message, line, column, severity, suppressed), `errors` (line, column and message for each
 * compiler error in the file), `phases` (time in microseconds per phase) and `reused` (whether an earlier request built the
 * setup).
 *
 * Set `command` to `trim` to close setups of the kind selected by `full` that have been idle for `idleMillis`, then close the
 * least recently used until at most `keep` remain. Set it to `count` to get the number of open setups of that kind.
 */
class DetektBridge : Function<Map<String, Any?>, Map<String, Any?>>, AutoCloseable {
    private val pooling = ReentrantLock()
    private val slots = mutableMapOf<String, Slot>()
    private val pluginLoaders = mutableMapOf<String, PluginLoader>()

    init {
        EventThread.retire()
    }

    override fun apply(request: Map<String, Any?>): Map<String, Any?> =
        when (request["command"]) {
            "trim" -> mapOf("closed" to trim(request["full"] == true, request["idleMillis"] as Long, request["keep"] as Int))
            "count" -> mapOf("count" to pooling.withLock { slots.values.count { it.full == (request["full"] == true) } })
            else -> analyze(request)
        }

    override fun close() {
        val all =
            pooling.withLock {
                slots.values.toList().also { slots.clear() }
            }
        all.forEach(::dispose)
    }

    private fun analyze(request: Map<String, Any?>): Map<String, Any?> {
        val phases = mutableMapOf<String, Long>()
        var mark = System.nanoTime()

        fun phase(name: String) {
            val now = System.nanoTime()
            phases[name] = (now - mark) / 1_000
            mark = now
        }
        val slot = acquire(request)
        var full: Setup? = null
        try {
            var reused = true
            val setup =
                slot.setup {
                    reused = false
                    create(request)
                }
            phase("setup")
            val target = setup.file(request.text("relPath"), request.text("content"))
            val context = request.pairs("context").map { (relPath, content) -> setup.file(relPath, content) }
            setup.join(listOf(target) + context)
            full = setup.takeIf { it.full }
            phase("parse")
            val errors = mutableListOf<List<String>>()
            val issues =
                if (setup.full) {
                    analyze(target) {
                        target.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS).filter { it.severity == KaSeverity.ERROR && it.factoryName !in ONE_FILE_ERRORS }.forEach { diagnostic ->
                            val start = getLineAndColumnRangeInPsiFile(diagnostic.psi.containingFile, diagnostic.psi.textRange).start
                            errors += listOf(start.line.toString(), start.column.toString(), diagnostic.defaultMessage)
                        }
                        phase("resolve")
                        setup.run(target)
                    }
                } else {
                    setup.run(target)
                }
            phase("rules")
            val kept = request["baseline"]?.let { BaselineResultMapping().filterByBaseline(Path.of(it.toString()), issues) } ?: issues
            phase("baseline")
            return mapOf("issues" to kept.map(::describe), "errors" to errors, "phases" to phases, "reused" to reused)
        } catch (failure: Throwable) {
            pooling.withLock {
                slot.broken = true
                slots.remove(slot.key, slot)
            }
            throw failure
        } finally {
            full?.forget()
            release(slot, (request["limit"] as? Int) ?: DEFAULT_LIMIT)
        }
    }

    private fun acquire(request: Map<String, Any?>): Slot =
        pooling.withLock {
            val key = request.text("setup")
            val slot = slots.getOrPut(key) { Slot(key, request["full"] == true) }
            slot.users++
            slot.usedAt = System.nanoTime()
            slot
        }

    private fun release(slot: Slot, limit: Int) {
        val closing =
            pooling.withLock {
                slot.users--
                val excess = slots.values.count { it.full == slot.full } - limit
                val evicted = slots.values.filter { it.full == slot.full && it.users == 0 }.sortedBy { it.usedAt }.take(excess.coerceAtLeast(0))
                evicted.forEach { slots.remove(it.key) }
                if (slot.broken && slot.users == 0) evicted + slot else evicted
            }
        closing.forEach(::dispose)
    }

    private fun trim(full: Boolean, idleMillis: Long, keep: Int): Int {
        val closing =
            pooling.withLock {
                val now = System.nanoTime()
                val idle = slots.values.filter { it.full == full && it.users == 0 }.sortedBy { it.usedAt }
                val expired = idle.filter { now - it.usedAt > idleMillis * 1_000_000 }
                val excess = slots.values.count { it.full == full } - expired.size - keep
                val chosen = expired + (idle - expired.toSet()).take(excess.coerceAtLeast(0))
                chosen.forEach { slots.remove(it.key) }
                chosen
            }
        closing.forEach(::dispose)
        return closing.size
    }

    private fun create(request: Map<String, Any?>): Setup {
        val plugins = plugins(request)
        try {
            return Setup(request, plugins)
        } catch (failure: Throwable) {
            forget(plugins)
            throw failure
        }
    }

    private fun plugins(request: Map<String, Any?>): PluginLoader? {
        val jars = request.texts("plugins")
        if (jars.isEmpty()) {
            return null
        }
        return pooling.withLock {
            pluginLoaders.getOrPut(request.text("pluginsName")) {
                PluginLoader(request.text("pluginsName"), URLClassLoader(jars.map { Path.of(it).toUri().toURL() }.toTypedArray(), javaClass.classLoader))
            }.also { it.users++ }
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
        pooling.withLock {
            if (--plugins.users == 0) {
                pluginLoaders.remove(plugins.name, plugins)
                plugins.loader.close()
            }
        }
    }

    private fun describe(issue: Issue): List<String> =
        listOf(
            issue.ruleInstance.id,
            issue.message,
            issue.location.source.line.toString(),
            issue.location.source.column.toString(),
            issue.severity.name,
            issue.suppressReasons.isNotEmpty().toString(),
        )
}

/** Hold the bridge's slot lock when accessing [users] because several slots can share a loader. */
private class PluginLoader(val name: String, val loader: URLClassLoader) {
    var users = 0
}

/** Hold the bridge's slot lock when accessing [users], [usedAt] or [broken]. The slot's own lock protects only the setup. */
private class Slot(val key: String, val full: Boolean) {
    var users = 0
    var usedAt = 0L
    var broken = false
    private val changing = ReentrantLock()
    private var setup: Setup? = null

    fun setup(create: () -> Setup): Setup =
        changing.withLock { setup ?: create().also { setup = it } }

    fun take(): Setup? =
        changing.withLock { setup.also { setup = null } }
}

private class Setup(request: Map<String, Any?>, val plugins: PluginLoader?) : AutoCloseable {
    val full = request["full"] == true
    private val base = Path.of(request.text("basePath"))
    private val mode = if (full) AnalysisMode.Full else AnalysisMode.Light
    private val settings: ProcessingSettings
    private val rules: List<RuleDescriptor>
    private val module: KaSourceModule

    init {
        val friends = request.texts("friends")
        val ruleLoader = plugins?.loader
        val spec =
            ProcessingSpec {
                logging {
                    outputChannel = Discard
                    errorChannel = Discard
                }
                project {
                    basePath = base
                    analysisMode = mode
                }
                config {
                    useDefaultConfig = request["buildUponDefaultConfig"] == true
                    configPaths = request.texts("configs").map(Path::of)
                }
                extensions {
                    if (ruleLoader != null) {
                        fromClassloader { ruleLoader }
                    }
                }
                compiler {
                    jvmTarget = request.text("jvmTarget")
                    classpath = request.texts("classpath").map(Path::of)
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

    fun file(relPath: String, content: String): KtFile {
        val virtualFile = PathedFile(base.resolve(relPath), StringUtilRt.convertLineSeparators(content))
        val factory = PsiFileFactory.getInstance(module.project) as PsiFileFactoryImpl
        return factory.trySetupPsiForFile(virtualFile, KotlinLanguage.INSTANCE, true, false) as KtFile
    }

    @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
    fun join(files: List<KtFile>) {
        val dangling = KaDanglingFileModuleImpl(files, module, KaDanglingFileResolutionMode.PREFER_SELF)
        files.forEach { it.explicitModule = dangling }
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

private class PathedFile(private val real: Path, text: String) : LightVirtualFile(real.fileName.toString(), KotlinFileType.INSTANCE, text) {
    override fun getPath(): String =
        real.toString()
}

private object Discard : Appendable {
    override fun append(text: CharSequence?): Appendable =
        this

    override fun append(text: CharSequence?, start: Int, end: Int): Appendable =
        this

    override fun append(character: Char): Appendable =
        this
}

private fun Map<String, Any?>.text(key: String): String =
    this[key] as String

private fun Map<String, Any?>.texts(key: String): List<String> =
    (this[key] as? List<*>).orEmpty().map { it as String }

private fun Map<String, Any?>.pairs(key: String): List<Pair<String, String>> =
    (this[key] as? List<*>).orEmpty().map { (it as List<*>).let { pair -> pair[0] as String to pair[1] as String } }

private val WORKAROUND_CONFIGURATION =
    Class.forName("dev.detekt.core.tooling.ProcessingSpecSettingsBridgeKt")
        .getDeclaredMethod("workaroundConfiguration", ProcessingSpec::class.java, Config::class.java)
        .apply { isAccessible = true }

private val ENVIRONMENT =
    ProcessingSettings::class.java.getDeclaredField("environmentAware").apply { isAccessible = true }

private const val DEFAULT_LIMIT = 4

/** Analyzing one file against its module's compiled classes can make a sealed class and its subclass appear to belong to different modules. */
private val ONE_FILE_ERRORS = setOf("SEALED_INHERITOR_IN_DIFFERENT_MODULE")
