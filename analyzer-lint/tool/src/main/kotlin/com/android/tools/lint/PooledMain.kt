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
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.RebuiltJars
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
import java.nio.file.Path

/**
 * Lint's command-line entry point with a compiler environment cached in [seat] for each classpath. Runs read the Kotlin file
 * under analysis from memory instead of the environment's source index. They read resources from disk and resolve the classes
 * they name in the cached environment. As in command-line lint, build scripts run in a separate environment and come from
 * disk. Lint handles argument parsing, configuration, detectors, baselines and reporting.
 *
 * Lint infers the scope of the run from the files listed in the project, as it does for an open file in an editor. It skips
 * issues whose declared scopes require more files. The standard command-line entry point runs every check that doesn't require
 * all of a project's sources, resources or classes. The scope excludes the manifest if it might differ from the one the build
 * would merge.
 *
 * Each run records whether a check read the merged manifest and which issues rely on checks that collect data for an
 * application-wide decision at the end of the run. Those checks have data from only one file.
 *
 * For test sources and test fixtures, the build's lint task analyzes each separately without the module's resources. It saves
 * unresolved findings for checks to evaluate against the main resources when generating the report. To reproduce this
 * behavior, run [Pass.ANALYSIS] (`--analyze-only`) followed by [Pass.REPORT] (`--report-only`). Lint runs both passes and
 * reads the first pass's partial results from the directory specified by the lint project.
 *
 * Checks that query the project for its build variant and the evaluator that maps jars to libraries use the variant from the
 * build's lint model, as they do in the build. The lint client gets no variant because it would reuse the build's directories.
 * The run records which checks it can't evaluate because the model is missing or a check asked about a jar discovered by sync
 * after the model was written.
 *
 * @param seat cache for this classpath's environment, held by the caller throughout the run
 * @param emptyDirectory existing empty directory to use as the cached environment's only source root
 * @param file path on disk of the file under analysis, as listed in the lint project
 * @param beside other Kotlin files in the module, keyed by path and served from memory so references resolve to source instead
 *     of the last compiled classes
 * @param checkTestSources whether to run every check on test sources too
 * @param everyResource whether the project lists every file the module's cross-resource checks read
 * @param mergedManifest whether the listed manifest matches the one the build would merge for the module
 * @param surroundings other inputs the build's lint task supplies for a Kotlin file
 * @param pass phase of the lint run to execute
 * @param listing record of checks that access the module's files
 * @param asks record of checks that request information unavailable from the build's lint model
 * @param leftovers cleanup for state left in the cached environment by this run. If cleanup fails, the environment closes.
 */
class PooledMain internal constructor(
    private val seat: Seat,
    private val emptyDirectory: File,
    private val file: File,
    private val content: String,
    private val beside: Map<Path, String>,
    private val checkTestSources: Boolean,
    private val everyResource: Boolean,
    private val mergedManifest: Boolean,
    private val surroundings: Surroundings,
    private val pass: Pass,
    private val listing: Listing,
    private val asks: ModelAsks,
    private val leftovers: Leftovers,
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
                    RebuiltJars.fresh(libraries) {
                        super.initializeProjects(driver, knownProjects)
                        held(libraries, checkNotNull(uastEnvironment))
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
        private fun held(libraries: List<String>, environment: UastEnvironment) {
            val structure = KotlinProjectStructureProvider.getInstance(environment.ideaProject) as KotlinStaticProjectStructureProvider
            val scopes =
                structure.allModules
                    .flatMap { it.directRegularDependencies }
                    .filterIsInstance<KaLibraryModule>()
                    .map { it.contentScope }
            val lacking = unread(libraries, scopes) ?: return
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
                val skipped = context.driver.skipAnnotations
                if (skipped != null && isAnnotatedWithSkipAnnotation(source, skipped)) {
                    return null
                }
                return UastFacade.convertElementWithParent(source, UFile::class.java) as? UFile
            }

            @OptIn(KaExperimentalApi::class, KaPlatformInterface::class)
            private fun load(): KtFile {
                val structure = KotlinProjectStructureProvider.getInstance(ideaProject) as KotlinStaticProjectStructureProvider
                val source = kotlinFile(structure.allModules.filterIsInstance<KaSourceModule>().single(), file.toPath(), content, beside, null)
                pin = analyze(source) { this }
                classes = InMemoryClasses.of(ideaProject).also { it.files = (checkNotNull(source.explicitModule) as KaDanglingFileModule).files }
                return source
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
