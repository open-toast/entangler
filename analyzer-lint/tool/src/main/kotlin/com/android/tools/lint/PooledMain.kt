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

package com.android.tools.lint

import com.android.ide.common.rendering.api.ResourceNamespace
import com.android.ide.common.resources.ResourceRepository
import com.android.resources.ResourceType
import com.android.tools.lint.checks.DesugaredMethodLookup
import com.android.tools.lint.client.api.LintDriver
import com.android.tools.lint.client.api.LintDriver.DriverMode
import com.android.tools.lint.client.api.LintListener
import com.android.tools.lint.client.api.LintRequest
import com.android.tools.lint.client.api.ResourceReference
import com.android.tools.lint.client.api.ResourceRepositoryScope
import com.android.tools.lint.client.api.UastParser
import com.android.tools.lint.detector.api.AnsweredFolders
import com.android.tools.lint.detector.api.Context
import com.android.tools.lint.detector.api.INSTRUMENTATION_TEST_FOLDERS
import com.android.tools.lint.detector.api.Incident
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.PartialResult
import com.android.tools.lint.detector.api.Project
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.SourceSetType
import com.android.tools.lint.detector.api.TEST_FIXTURES_FOLDERS
import com.android.tools.lint.detector.api.TextFormat
import com.android.tools.lint.detector.api.UNIT_TEST_FOLDERS
import com.android.tools.lint.helpers.DefaultJavaEvaluator
import com.android.tools.lint.model.LintModelLibrary
import com.android.tools.lint.model.LintModelSerialization
import com.android.tools.lint.model.LintModelVariant
import com.toasttab.entangler.analyzer.lint.tool.DirectoryReaders
import com.toasttab.entangler.analyzer.lint.tool.InMemoryClasses
import com.toasttab.entangler.analyzer.lint.tool.InMemoryResolution
import com.toasttab.entangler.analyzer.lint.tool.Listing
import com.toasttab.entangler.analyzer.lint.tool.ModelAsks
import com.toasttab.entangler.analyzer.lint.tool.Pass
import com.toasttab.entangler.analyzer.lint.tool.Seat
import com.toasttab.entangler.analyzer.lint.tool.Surroundings
import com.toasttab.entangler.analyzer.lint.tool.Unanswered
import com.toasttab.entangler.analyzer.shared.Copy
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.RebuiltJars
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.Warnings
import com.toasttab.entangler.analyzer.shared.copies
import com.toasttab.entangler.analyzer.shared.kotlinFile
import com.toasttab.entangler.analyzer.shared.unread
import org.jetbrains.kotlin.analysis.api.KaExperimentalApi
import org.jetbrains.kotlin.analysis.api.KaPlatformInterface
import org.jetbrains.kotlin.analysis.api.analyze
import org.jetbrains.kotlin.analysis.api.platform.projectStructure.KotlinProjectStructureProvider
import org.jetbrains.kotlin.analysis.api.projectStructure.KaDanglingFileModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaLibraryModule
import org.jetbrains.kotlin.analysis.api.projectStructure.KaSourceModule
import org.jetbrains.kotlin.analysis.api.projectStructure.explicitModule
import org.jetbrains.kotlin.analysis.api.standalone.base.projectStructure.KotlinStaticProjectStructureProvider
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UFile
import org.jetbrains.uast.UastFacade
import org.jetbrains.uast.visitor.AbstractUastVisitor
import org.w3c.dom.Document
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.file.Files
import java.nio.file.Path

/**
 * Lint's command-line entry point with a compiler environment cached in [seat] across runs for the same classpath. Lint reads
 * the Kotlin file from memory, bypassing the source index. It reads resources from disk and resolves the classes they name in
 * the cached environment. Build scripts run from disk in a separate environment. Lint handles argument parsing,
 * configuration, detectors, baselines and reporting.
 *
 * As in an editor, lint infers the scope from the project's file list and skips issues whose declared scopes require more
 * files. The standard command line runs every check that can run with incomplete sources, resources or classes. Lint excludes
 * the manifest from this run's scope if it might differ from the one the build would merge.
 *
 * Each run records whether any check read the merged manifest and which issues collected data for an application-wide
 * decision at the end of the run. Those checks saw only one file.
 *
 * The build analyzes test sources and test fixtures separately without module resources, then resolves pending findings
 * against the main resources. To match the build, run [Pass.ANALYSIS] (`--analyze-only`) followed by [Pass.REPORT]
 * (`--report-only`). The report pass reads the analysis output from the project's partial results directory.
 *
 * As in a build, lint uses the variant from the build's lint model when a check queries the project for its variant or asks
 * the evaluator which library owns a jar. Passing that variant to the lint client would make it reuse the build's
 * directories. The run flags checks it can't evaluate because they query a missing model or ask which library owns a jar that
 * sync discovered after the build wrote the model.
 *
 * @param seat cache for this classpath's environment. The caller must hold it throughout the run.
 * @param emptyDirectory existing empty directory to use as the cached environment's only source root
 * @param file path of the file on disk as listed by the lint project
 * @param origin path in the checkout used to trace a hidden compiled copy back to this file if it was the source
 * @param beside other Kotlin files in the module, keyed by path. Their in-memory sources take precedence over their compiled
 *     classes.
 * @param checkTestSources whether to run every check on test sources too
 * @param everyResource whether the project lists every resource file that the module's cross-resource checks read
 * @param mergedManifest whether the listed manifest matches the one the build would merge for the module
 * @param surroundings additional inputs the build's lint task supplies for a Kotlin file
 * @param pass phase of the lint run
 * @param listing records which checks access the module's files
 * @param asks records which checks request information unavailable from the build's lint model
 * @param leftovers cleans up the cached environment after the run. The environment closes if cleanup fails.
 * @param warnings prints each warning about this version of lint or the compiler once
 * @param hiding uses the environment's libraries and classpath to create a filter that hides compiled copies
 */
class PooledMain internal constructor(
    private val seat: Seat,
    private val emptyDirectory: File,
    private val file: File,
    private val content: String,
    private val origin: Path,
    private val beside: Map<Path, String>,
    private val checkTestSources: Boolean,
    private val everyResource: Boolean,
    private val mergedManifest: Boolean,
    private val surroundings: Surroundings,
    private val pass: Pass,
    private val listing: Listing,
    private val asks: ModelAsks,
    private val leftovers: Leftovers,
    private val warnings: Warnings,
    private val hiding: (List<Any>, List<String>) -> Superseded,
) : Main() {
    /** Whether this run reused a compiler environment from an earlier run. */
    var reused = false
        private set

    /** Whether lint read the file from memory. Discard the result if this is false. */
    var served = false
        private set

    /** Whether any check read the module's merged manifest. */
    var readManifest = false
        private set

    internal val won: MutableSet<Copy> = mutableSetOf()

    internal var unread: Copy? = null
        private set

    /** The IDs of issues whose checks collected partial results for analysis across files. */
    val gathered: MutableSet<String> = mutableSetOf()

    private val canonical = file.canonicalFile
    private val kotlin = file.name.endsWith(KOTLIN)
    private val sourceSet = SourceSetType.entries.firstOrNull { it.name == surroundings.sourceSet }
    private var pooled = false
    private var pin: Any? = null
    private var loaded: KtFile? = null
    private var classes: InMemoryClasses? = null
    private val unanswered = Unanswered()

    override fun run(args: Array<String>): Int {
        AnsweredFolders.asking.set(listing::asked)
        AnsweredVariant.asking.set(::variant)
        try {
            val state = ArgumentState()
            val flags = FLAGS.get(this) as LintCliFlags
            val client = PooledClient(flags, state, checkNotNull(CLIENT_ID.call(null, args)) as String)
            var exit = checkNotNull(PARSE_ARGUMENTS.call(this, args, client, state)) as Int
            flags.isCheckTestSources = checkTestSources
            if (exit != LintCliFlags.ERRNO_INTERNAL_CONTINUE) {
                return exit
            }
            INITIALIZE_PATH_VARIABLES.call(this, state, client)
            INITIALIZE_CONFIGURATIONS.call(this, client, state)
            exit = checkNotNull(INITIALIZE_REPORTERS.call(this, client, state)) as Int
            if (exit != LintCliFlags.ERRNO_INTERNAL_CONTINUE) {
                return exit
            }
            val request = checkNotNull(CREATE_LINT_REQUEST.call(null, client, state)) as LintRequest
            return checkNotNull(RUN.call(this, client, request, state)) as Int
        } catch (failure: Throwable) {
            seat.dispose()
            throw failure
        } finally {
            AnsweredFolders.asking.remove()
            AnsweredVariant.asking.remove()
            classes?.files = emptyList()
            classes = null
            if (seat.environment?.let { leftovers.clear(it.ideaProject) } == false) {
                seat.dispose()
            }
            pin = null
        }
    }

    private fun variant(stock: LintModelVariant?): LintModelVariant? {
        val asker = asks.asker() ?: return stock
        val modeled = model()
        if (modeled == null) {
            asks.unanswered(asker)
        }
        return modeled ?: stock
    }

    private fun model(): LintModelVariant? {
        val directory = surroundings.model ?: return null
        return seat.model?.takeIf { it.first == directory }?.second
            ?: LintModelSerialization.readModule(directory).variants.first().also { seat.model = directory to it }
    }

    private inner class Identifying(
        idea: com.intellij.openapi.project.Project,
        project: Project
    ) : DefaultJavaEvaluator(idea, project) {
        override fun findOwnerLibrary(jarFile: String): LintModelLibrary? {
            val library = super.findOwnerLibrary(jarFile)
            if (library == null && File(jarFile) in surroundings.synced) {
                asks.asker()?.let(asks::unanswered)
            }
            return library
        }
    }

    private inner class PooledClient(
        flags: LintCliFlags,
        state: ArgumentState,
        clientName: String
    ) : MainLintClient(flags, state, clientName) {
        override fun configureLintRequest(request: LintRequest) {
            super.configureLintRequest(request)
            val projects = request.getProjects() ?: return
            val given = Scope.infer(projects)
            if (projects.any { project -> project.subset.orEmpty().any { it.name.endsWith(KOTLIN_SCRIPT) } }) {
                given += Scope.JAVA_FILE
            }
            if (everyResource) {
                given += Scope.ALL_RESOURCE_FILES
            }
            if (!mergedManifest) {
                given -= Scope.MANIFEST
            }
            request.setScope(given)
        }

        override fun getMergedManifest(project: Project): Document? {
            readManifest = true
            return super.getMergedManifest(project)
        }

        override fun getPartialResults(project: Project, issue: Issue): PartialResult {
            gathered += issue.id
            return super.getPartialResults(project, issue)
        }

        override fun initializeProjects(driver: LintDriver?, knownProjects: Collection<Project>) {
            driver?.addLintListener { running, type, _, _ ->
                if (type == LintListener.EventType.STARTING) {
                    seat.keep(running.registry)
                    val configuration = knownProjects.first().getConfiguration(running)
                    val checked =
                        running.registry.issues.filter {
                            it.implementation.isAdequate(running.scope) && it.id !in flags.suppressedIds && configuration.isEnabled(it)
                        }
                    asks.watch(checked, checked.filter { configuration.getSeverity(it).isError })
                    val reading = DirectoryReaders.among(checked)
                    val errors = reading.filter { configuration.getSeverity(it).isError }
                    if (AnsweredFolders.telling) {
                        listing.watch(reading, errors)
                    } else {
                        listing.leftOut(reading, errors)
                        flags.suppressedIds += reading.map { it.id }
                    }
                }
            }
            if (!file.name.endsWith(KOTLIN) || pass == Pass.REPORT) {
                served = true
            }
            if (!file.name.endsWith(KOTLIN) && !file.name.endsWith(XML)) {
                super.initializeProjects(driver, knownProjects)
                return
            }
            val projects = knownProjects.flatMap { listOf(it) + it.allLibraries }.distinct()
            val manual = projects.filterIsInstance<ManualProject>()
            val copies = seat.learned.all()
            if (kotlin && seat.superseded?.read(emptySet(), copies) == false) {
                seat.dispose()
            }
            val kept = seat.environment
            if (manual.size != projects.size || (driver?.mode == DriverMode.MERGE && kept == null)) {
                super.initializeProjects(driver, knownProjects)
                return
            }
            if (kept != null) {
                uastEnvironment = kept
                projects.forEach { it.ideaProject = kept.ideaProject }
                reused = true
            } else {
                val libraries = manual.flatMap { it.getJavaLibraries(true) + it.testLibraries }.map { it.path }
                val folders = manual.map { Folders(it.javaSourceFolders, it.testSourceFolders, it.generatedSourceFolders) }
                manual.forEach {
                    it.setSources(listOf(emptyDirectory), emptyList())
                    it.setTestSources(emptyList(), emptyList())
                    it.setGeneratedSources(emptyList(), emptyList())
                }
                try {
                    RebuiltJars.fresh(libraries, warnings) {
                        super.initializeProjects(driver, knownProjects)
                        seat.superseded = held(libraries, checkNotNull(uastEnvironment)).also { it.read(emptySet(), copies) }
                    }
                } finally {
                    manual.zip(folders).forEach { (project, original) ->
                        project.setSources(original.main, emptyList())
                        project.setTestSources(original.test, emptyList())
                        project.setGeneratedSources(original.generated, emptyList())
                    }
                }
                seat.environment = checkNotNull(uastEnvironment)
            }
            InMemoryResolution.install()
            pooled = true
            if (kotlin && sourceSet != null && surroundings.backported.isNotEmpty()) {
                projects.forEach { it.putClientProperty(sourceSet, backported()) }
            }
            if (kotlin) {
                projects.forEach {
                    it.putClientProperty(UNIT_TEST_FOLDERS, surroundings.unitTests)
                    it.putClientProperty(INSTRUMENTATION_TEST_FOLDERS, surroundings.instrumentedTests)
                    it.putClientProperty(TEST_FIXTURES_FOLDERS, surroundings.testFixtures)
                }
            }
        }

        @OptIn(KaPlatformInterface::class)
        private fun held(libraries: List<String>, environment: UastEnvironment): Superseded {
            val structure = KotlinProjectStructureProvider.getInstance(environment.ideaProject) as KotlinStaticProjectStructureProvider
            val modules = structure.allModules.flatMap { it.directRegularDependencies }.filterIsInstance<KaLibraryModule>()
            val superseded = hiding(modules, libraries)
            val lacking = unread(libraries, modules.map { it.contentScope }) ?: return superseded
            RebuiltJars.reread()
            uastEnvironment = null
            environment.dispose()
            error(lacking)
        }

        private fun backported(): DesugaredMethodLookup {
            val files = surroundings.backported
            return seat.backported?.takeIf { it.first == files }?.second
                ?: DesugaredMethodLookup.createDesugaredMethodLookup(files).also { seat.backported = files to it }
        }

        override fun getResources(project: Project, scope: ResourceRepositoryScope): ResourceRepository {
            if (!kotlin || scope == ResourceRepositoryScope.ANDROID) {
                return super.getResources(project, scope)
            }
            if (pass == Pass.ANALYSIS) {
                return unanswered.noting(LintResourceRepository.Companion.EmptyRepository)
            }
            val kept =
                seat.resources?.takeIf { it.first == surroundings.resourcesStamp }?.second
                    ?: LintResourceRepository
                        .createFromFolder(this, surroundings.resources.asSequence(), null, null, ResourceNamespace.TODO())
                        .also { seat.resources = surroundings.resourcesStamp to it }
            return if (pass == Pass.REPORT) kept else unanswered.noting(kept)
        }

        override fun report(context: Context, incident: Incident, format: TextFormat) {
            if (unanswered.explains(incident.issue) { named(incident) }) {
                return
            }
            super.report(context, incident, format)
        }

        private fun named(incident: Incident): Set<Pair<ResourceType, String>> {
            val named = mutableSetOf<Pair<ResourceType, String>>()
            (incident.scope as? UElement)?.accept(
                object : AbstractUastVisitor() {
                    override fun visitElement(node: UElement): Boolean {
                        ResourceReference.get(node)?.let { named += it.type to it.name }
                        return false
                    }
                }
            )
            return named
        }

        override fun disposeProjects(knownProjects: Collection<Project>) {
            if (pooled) {
                uastEnvironment = null
            }
            super.disposeProjects(knownProjects)
        }

        override fun getUastParser(project: Project?): UastParser =
            if (pooled) InMemoryParser(project) else super.getUastParser(project)

        private inner class InMemoryParser(
            project: Project?
        ) : LintCliUastParser(project) {
            init {
                // Resource checks can look up classes before lint parses any source. The reused environment already supports those lookups.
                prepared = true
            }

            override fun createEvaluator(project: Project?, p: com.intellij.openapi.project.Project): DefaultJavaEvaluator =
                Identifying(p, checkNotNull(project))

            override fun parse(context: JavaContext): UFile? {
                if (sourceSet != null) {
                    context.sourceSetType = sourceSet
                    context.isTestSource = sourceSet != SourceSetType.MAIN
                }
                if (context.uastFile != null) {
                    return context.uastFile
                }
                check(context.file.canonicalFile == canonical) { "lint asked for ${context.file}, which is not the file under analysis" }
                val source = loaded ?: load().also { loaded = it }
                served = true
                if (won.isNotEmpty() || unread != null) {
                    return null
                }
                val skipped = context.driver.skipAnnotations
                if (skipped != null && isAnnotatedWithSkipAnnotation(source, skipped)) {
                    return null
                }
                return UastFacade.convertElementWithParent(source, UFile::class.java) as? UFile
            }

            @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
            private fun load(): KtFile {
                val structure = KotlinProjectStructureProvider.getInstance(ideaProject) as KotlinStaticProjectStructureProvider
                val module = structure.allModules.filterIsInstance<KaSourceModule>().single()
                val source = kotlinFile(module, file.toPath(), content, beside + stale(), null)
                val files = (checkNotNull(source.explicitModule) as KaDanglingFileModule).files
                pin = analyze(source) { this }
                val here = file.toPath()
                val found = analyze(source) { copies(this, source, files) }
                won += found.map { if (Path.of(it.source) == here) it.copy(source = origin.toString()) else it }
                classes = InMemoryClasses.of(ideaProject, warnings).also { it.files = files }
                return source
            }

            // Hiding a compiled copy removes its declarations for every file in the environment. Include its source even when the current file never names it.
            private fun stale(): Map<Path, String> {
                val given = beside.keys + setOf(origin)
                val hidden = seat.learned.hidden().filter { Path.of(it.source) !in given }
                val texts = hidden.map { it.source }.distinct().associateWith { runCatching { Files.readString(Path.of(it)) }.getOrNull() }
                unread = hidden.filter { texts[it.source] == null }.minWithOrNull(compareBy({ it.source }, { it.held }))
                return texts.mapNotNull { (path, text) -> text?.let { Path.of(path) to it } }.toMap()
            }
        }
    }
}

private const val KOTLIN = ".kt"
private const val XML = ".xml"
private const val KOTLIN_SCRIPT = ".kts"

private class Folders(
    val main: List<File>,
    val test: List<File>,
    val generated: List<File>
)

private fun Method.call(receiver: Any?, vararg arguments: Any?): Any? =
    try {
        invoke(receiver, *arguments)
    } catch (failure: InvocationTargetException) {
        throw failure.cause ?: failure
    }

private fun hidden(name: String, vararg parameters: Class<*>): Method =
    Main::class.java.getDeclaredMethod(name, *parameters).apply { isAccessible = true }

private val FLAGS = Main::class.java.getDeclaredField("flags").apply { isAccessible = true }
private val CLIENT_ID = hidden("getClientId", Array<String>::class.java)
private val PARSE_ARGUMENTS = hidden("parseArguments", Array<String>::class.java, LintCliClient::class.java, Main.ArgumentState::class.java)
private val INITIALIZE_PATH_VARIABLES = hidden("initializePathVariables", Main.ArgumentState::class.java, LintCliClient::class.java)
private val INITIALIZE_CONFIGURATIONS = hidden("initializeConfigurations", LintCliClient::class.java, Main.ArgumentState::class.java)
private val INITIALIZE_REPORTERS = hidden("initializeReporters", LintCliClient::class.java, Main.ArgumentState::class.java)
private val CREATE_LINT_REQUEST = hidden("createLintRequest", LintCliClient::class.java, Main.ArgumentState::class.java)
private val RUN = hidden("run", LintCliClient::class.java, LintRequest::class.java, Main.ArgumentState::class.java)
