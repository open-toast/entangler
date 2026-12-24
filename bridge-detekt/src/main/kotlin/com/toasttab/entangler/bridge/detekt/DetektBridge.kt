package com.toasttab.entangler.bridge.detekt

import com.intellij.openapi.util.text.StringUtilRt
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.impl.PsiFileFactoryImpl
import com.intellij.testFramework.LightVirtualFile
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
import java.nio.file.Path
import java.util.function.Function

/**
 * A detekt bridge that analyzes in-memory files and reuses compiler sessions across requests.
 *
 * Each request identifies a setup by configuration, base path and classpath. The first request loads the rules and builds the
 * compiler session. Later requests add only their own files. Detekt runs the rules and handles suppression, path filters and
 * baseline matching.
 *
 * The request contains `setup`, `limit`, `full`, `basePath`, `configs`, `buildUponDefaultConfig`, `classpath`, `friends`,
 * `jvmTarget`, `path`, `content`, `context` (path and content pairs for files the analyzed file may reference) and `baseline`.
 *
 * The reply contains `issues` (rule, message, line, column, severity, suppressed), `errors` (line, column and message for each
 * compiler error in the file) and `phases` (time in microseconds per phase).
 */
class DetektBridge : Function<Map<String, Any?>, Map<String, Any?>>, AutoCloseable {
    private val setups = LinkedHashMap<String, Setup>(8, 0.75f, true)

    @Synchronized
    override fun apply(request: Map<String, Any?>): Map<String, Any?> {
        val phases = LinkedHashMap<String, Long>()
        var mark = System.nanoTime()

        fun phase(name: String) {
            val now = System.nanoTime()
            phases[name] = (now - mark) / 1_000
            mark = now
        }
        val setup = setup(request)
        phase("setup")
        val target = setup.file(Path.of(request.text("path")), request.text("content"))
        val context = request.pairs("context").map { (path, content) -> setup.file(Path.of(path), content) }
        setup.join(listOf(target) + context)
        phase("parse")
        val errors = ArrayList<List<String>>()
        val issues =
            if (setup.full) {
                analyze(target) {
                    target.collectDiagnostics(KaDiagnosticCheckerFilter.ONLY_COMMON_CHECKERS).filter { it.severity == KaSeverity.ERROR }.forEach { diagnostic ->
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
        return mapOf("issues" to kept.map(::describe), "errors" to errors, "phases" to phases)
    }

    @Synchronized
    override fun close() {
        setups.values.forEach(Setup::close)
        setups.clear()
    }

    private fun setup(request: Map<String, Any?>): Setup {
        val key = request.text("setup")
        setups[key]?.let { return it }
        val created = Setup(request)
        setups[key] = created
        val limit = (request["limit"] as? Int) ?: DEFAULT_LIMIT
        while (setups.size > limit) {
            val eldest = setups.entries.first()
            setups.remove(eldest.key)
            eldest.value.close()
        }
        return created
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

private class Setup(request: Map<String, Any?>) : AutoCloseable {
    val full = request["full"] == true
    private val mode = if (full) AnalysisMode.Full else AnalysisMode.Light
    private val settings: ProcessingSettings
    private val rules: List<RuleDescriptor>
    private val module: KaSourceModule

    init {
        val friends = request.texts("friends")
        val spec =
            ProcessingSpec {
                logging {
                    outputChannel = Discard
                    errorChannel = Discard
                }
                project {
                    basePath = Path.of(request.text("basePath"))
                    analysisMode = mode
                }
                config {
                    useDefaultConfig = request["buildUponDefaultConfig"] == true
                    configPaths = request.texts("configs").map(Path::of)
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

    fun file(path: Path, content: String): KtFile {
        val virtualFile = PathedFile(path, StringUtilRt.convertLineSeparators(content))
        val factory = PsiFileFactory.getInstance(module.project) as PsiFileFactoryImpl
        return factory.trySetupPsiForFile(virtualFile, KotlinLanguage.INSTANCE, true, false) as KtFile
    }

    @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
    fun join(files: List<KtFile>) {
        val dangling = KaDanglingFileModuleImpl(files, module, KaDanglingFileResolutionMode.PREFER_SELF)
        files.forEach { it.explicitModule = dangling }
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
