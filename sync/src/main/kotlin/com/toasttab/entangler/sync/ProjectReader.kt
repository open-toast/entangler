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

package com.toasttab.entangler.sync

import groovy.json.JsonOutput
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.FileCollectionDependency
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.configuration.BuildFeatures
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import java.io.File
import java.security.MessageDigest
import java.util.HexFormat
import java.util.ServiceLoader
import javax.inject.Inject

typealias Entry = MutableMap<String, Any?>

/** Creates an [Entry] from [pairs]. */
fun entry(vararg pairs: Pair<String, Any?>): Entry =
    linkedMapOf(*pairs)

/**
 * The model reported by one project.
 *
 * @property project the project's part of the model as JSON
 * @property shared JSON data shared with other projects, keyed first by section ID and then by the ID the section assigns
 *     to each item
 */
class Model(
    val project: String,
    val shared: Map<String, Map<String, String>>
)

/**
 * A reader for one project's static analysis settings from its configured tasks, extensions and configurations. It resolves
 * dependencies for compile classpaths and for the data each analyzer's [SectionReader] reads. It never compiles or runs
 * project sources.
 *
 * @property project the Gradle project to read
 * @param root the checkout containing the build. Paths within the checkout are reported relative to this directory.
 */
class ProjectReader(
    val project: Project,
    val root: String
) {
    /** The canonical path to the checkout, with symbolic links resolved. */
    val checkout: String = File(root).canonicalPath

    /**
     * Task types by task name, read without creating the tasks. Tasks are sorted by name because Gradle lists them in
     * registration order, which can vary between builds.
     */
    val classes: Map<String, Class<*>> =
        project.tasks.collectionSchema.elements.sortedBy { it.name }.associate { it.name to it.publicType.concreteClass }

    /** Task type names keyed by task name. */
    val types: Map<String, String> = classes.mapValues { it.value.name }

    /** The analyzer for each task that runs exactly one analyzer and does no other work, keyed by task name. */
    val analysis: MutableMap<String, String> = linkedMapOf()

    internal val owned: List<String> = READERS.flatMap { it.owns }

    internal var members: Members = GRADLE

    /** The project's compile dependencies. */
    val compilation: Compilation by lazy { compilation() }

    /** The sorted names of project tasks that compile Kotlin or Java for a source set. */
    val compiles: List<String> by lazy { types.keys.filter { name -> name.startsWith("compile") && COMPILERS.any(name::endsWith) }.sorted() }

    private val compiled: Compiled by lazy { classpaths(compiles) }

    /** The Kotlin compile classpaths the project could read, keyed by task name. */
    val classpaths: Map<String, List<String>> by lazy { compiled.read }

    /** The reasons the project couldn't read Kotlin compile classpaths, keyed by task name. */
    val unread: Map<String, String> by lazy { compiled.unread }

    /** The source directories the project reports for each Kotlin compile task, keyed by task name. */
    val sources: Map<String, List<String>> by lazy { sources(compiles) }

    /** The class output directory the project reports for each compile task, keyed by task name. */
    val outputs: Map<String, String> by lazy { outputs(compiles) }

    /**
     * Returns the files in [libraries] in collection order, using the same paths as [classpaths]. Reads analysis and
     * compile classpaths the same way, without building anything. Throws if the files can't be read this way.
     */
    fun held(libraries: FileCollection): List<String> =
        files(libraries, members).map(::rel)

    /**
     * Returns the task name if [held] is a task provider or a mapping of one. Returns null if [held] isn't a provider.
     * Throws if the task can't be identified from the provider on this version of Gradle.
     */
    fun producer(held: Any?): String? =
        producer(held, members)

    /** Returns a summary of the read error [failure] in the format used by [unread]. */
    fun why(failure: Throwable): String {
        val causes = generateSequence(failure) { it.cause }.take(CAUSES).toList()
        val said = causes.map { it.message.orEmpty().lineSequence().first() }.filter { it.isNotEmpty() }
        return listOfNotNull(said.firstOrNull(), said.lastOrNull()).distinct().joinToString(" ").take(UNABLE_LENGTH)
    }

    /** Returns the model reported by this project. */
    fun read(): Model {
        val sections = READERS.mapNotNull { reader -> reader.read(this)?.let { reader.id to it } }
        val graph = TaskGraph(this)
        val offers = offers(compilation.usual, false)
        val fixtures = offers(compilation.usual, true)
        val reported =
            entry(
                "path" to project.path,
                "dir" to rel(project.projectDir),
                "script" to project.buildFile.takeIf { it.exists() }?.let(::rel),
                "read" to project.buildFile.takeIf { it.exists() }?.let { sha256(it.readBytes()) },
                "sets" to File(project.projectDir, "src").list().orEmpty().sorted(),
                "included" to if (project.path == ":") project.gradle.includedBuilds.map { rel(it.projectDir) } else emptyList(),
                "compile" to compilation.entry,
                "sections" to sections.associateTo(linkedMapOf()) { (id, section) -> id to section.entry(graph) },
                "offers" to offers,
                "fixtures" to fixtures,
                "classes" to classes(),
                "tasks" to graph.tasks,
                "umbrellas" to graph.umbrellas,
                "compiles" to compiles,
                "friends" to friends(compiles),
                "sources" to sources,
                "classpaths" to compiled.read,
                "unread" to compiled.unread,
                "awaited" to compiled.awaited,
                "unvisited" to compiled.unvisited,
                "outputs" to outputs,
                "generates" to classes.filterValues { type -> GENERATORS.any { implements(type, it) } }.keys.sorted(),
                "builders" to builders((offers + fixtures).flatten().toSet()),
                "gradle" to gradle()
            )
        val shared = sections.filter { it.second.shared.isNotEmpty() }.associate { (id, section) -> id to section.shared }
        return Model(JsonOutput.toJson(reported), shared)
    }

    private fun gradle(): Entry? =
        if (project.path == ":") entry("version" to project.gradle.gradleVersion, "isolated" to isolated(BUILD_FEATURES)) else null

    internal fun isolated(features: String): Boolean =
        try {
            Class.forName(features, false, Project::class.java.classLoader)
            project.objects.newInstance(Features::class.java).features.isolatedProjects.active.get()
        } catch (_: ClassNotFoundException) {
            false
        }

    /** Returns the path to [file] relative to the checkout, or its absolute path if it's outside the checkout. */
    fun rel(file: File): String {
        val path = file.canonicalPath
        return when {
            path == checkout -> ""
            path.startsWith(checkout + File.separator) -> path.substring(checkout.length + 1)
            else -> path
        }
    }

    /** Returns the task named [name], creating it if necessary. */
    fun task(name: String): Task =
        project.tasks.named(name).get()

    /**
     * Lists the dependencies declared by [configuration] without resolving them. Lists files by path, projects as `project:<path>`
     * and other dependencies by coordinate.
     */
    fun declared(configuration: Configuration?): List<String> =
        configuration?.dependencies.orEmpty().flatMap { dependency ->
            when (dependency) {
                is FileCollectionDependency -> dependency.files.files.map(::rel)
                is ProjectDependency -> listOf("project:${dependency.path}")
                else -> listOf("${dependency.group}:${dependency.name}:${dependency.version}")
            }
        }

    /**
     * Returns up to 300 characters of the first line of [failure] to report an unreadable format or plugin. Rethrows
     * [failure] if Gradle is offline and can't fetch a required resource. An online sync may succeed.
     */
    fun unable(failure: Exception): String {
        if (project.gradle.startParameter.isOffline && unfetched(failure, 0)) {
            throw failure
        }
        return failure.toString().lineSequence().first().take(UNABLE_LENGTH)
    }

    private fun offers(usual: List<String>, fixtures: Boolean): List<List<String>> =
        project.configurations.names
            .filter { it == "apiElements" || it.endsWith("ApiElements") }
            .map(project.configurations::getByName)
            .filter { it.isCanBeConsumed && !it.isCanBeResolved && offered(it, fixtures) }
            .map { elements ->
                val byType =
                    (
                        elements.outgoing.artifacts +
                            elements.outgoing.variants.flatMap {
                                it.artifacts
                            }
                        )
                        .groupBy({ it.type }, { rel(it.file) })
                val android = byType["android-classes-jar"].orEmpty()
                elements.name to (if (android.isEmpty()) byType["jar"].orEmpty() else android + byType["r-class-jar"].orEmpty()).distinct()
            }
            .filter { (_, jars) -> jars.isNotEmpty() }
            .sortedWith(compareBy({ (name, _) -> if (usual.any { name.lowercase().startsWith(it.lowercase()) }) 0 else 1 }, { it.first }))
            .map { it.second }

    private fun offered(elements: Configuration, fixtures: Boolean): Boolean {
        val capabilities = elements.outgoing.capabilities
        return if (fixtures) capabilities.any { it.name.endsWith(TEST_FIXTURES) } else capabilities.isEmpty()
    }

    private fun builders(offered: Set<String>): Map<String, String> =
        classes
            .filterValues { offered.isNotEmpty() && implements(it, JAR_TASK) }
            .keys
            .mapNotNull { name ->
                try {
                    val jar = task(name) as AbstractArchiveTask
                    rel(jar.archiveFile.get().asFile).takeIf { it in offered }?.let { it to jar.path }
                } catch (_: Exception) {
                    null
                }
            }
            .toMap(sortedMapOf())

    private fun friends(compiles: List<String>): Map<String, List<String>> =
        compiles
            .filter { implements(classes[it], KOTLIN_COMPILE) }
            .mapNotNull { name ->
                try {
                    name to task(name).read<FileCollection>("friendPaths").files.map(::rel)
                } catch (_: Exception) {
                    null
                }
            }
            .toMap(sortedMapOf())

    private fun sources(compiles: List<String>): Map<String, List<String>> =
        compiles
            .filter { implements(classes[it], KOTLIN_COMPILE) }
            .mapNotNull { name ->
                task(name).field("sourceFiles")?.let { given -> name to trees(given).mapNotNull { it["path"] as? String }.distinct() }
            }
            .toMap(sortedMapOf())

    private fun classpaths(compiles: List<String>): Compiled {
        val tasks = compiles.filter { implements(classes[it], KOTLIN_COMPILE) }
        if (!project.gradle.startParameter.isOffline) {
            return Compiled(emptyMap(), tasks.associateWithTo(sortedMapOf()) { ONLINE }, emptyMap(), null)
        }
        val read = sortedMapOf<String, List<String>>()
        val unread = sortedMapOf<String, String>()
        val awaited = sortedMapOf<String, String>()
        var unvisited: String? = null
        for (name in tasks) {
            try {
                val libraries = task(name).read<FileCollection>("libraries")
                val placed = runCatching { files(libraries, members) }
                val failure = placed.exceptionOrNull()
                if (failure is Unwritten) {
                    unread[name] = why(failure)
                    awaited[name] = rel(failure.file)
                } else {
                    if (failure is Unavailable) {
                        unvisited = unvisited ?: why(failure)
                    }
                    val whole = placed.getOrNull() ?: libraries.files.toList()
                    if (failure != null) {
                        unvisited = unvisited ?: why(failure)
                    }
                    read[name] = whole.map(::rel)
                }
            } catch (failure: Throwable) {
                unread[name] = why(failure)
            }
        }
        return Compiled(read, unread, awaited, unvisited)
    }

    private fun outputs(compiles: List<String>): Map<String, String> =
        compiles
            .mapNotNull { name ->
                runCatching { name to rel(task(name).read<Provider<FileSystemLocation>>("destinationDirectory").get().asFile) }.getOrNull()
            }
            .toMap(sortedMapOf())

    private fun classes(): List<String> =
        try {
            (project.extensions.findByName("sourceSets") as? SourceSetContainer)
                ?.findByName("main")
                ?.output
                ?.classesDirs
                ?.files
                ?.map(::rel)
                .orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
}

private class Compiled(
    val read: Map<String, List<String>>,
    val unread: Map<String, String>,
    val awaited: Map<String, String>,
    val unvisited: String?,
)

/** The reason recorded in each compile task's `unread` entry when an online sync skips all classpaths. */
const val ONLINE = "the sync ran online"

internal abstract class Features
@Inject
constructor(
    val features: BuildFeatures
)

private const val UNABLE_LENGTH = 300
private const val BUILD_FEATURES = "org.gradle.api.configuration.BuildFeatures"

private const val OFFLINE = "offline mode"
private const val CAUSES = 32

private fun unfetched(failure: Throwable, depth: Int): Boolean =
    depth < CAUSES &&
        (
            failure.message.orEmpty().contains(OFFLINE) ||
                (failure.readOrNull<List<Throwable>>("causes") ?: listOfNotNull(failure.cause)).any { unfetched(it, depth + 1) }
            )

internal const val AGENT_MARKER = "entangler.gradle.agent"


private val READERS: List<SectionReader> =
    ServiceLoader.load(SectionReader::class.java, SectionReader::class.java.classLoader).sortedBy { it.id }

/** Returns the SHA-256 hash of [bytes] in hexadecimal. */
fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

private const val JAR_TASK = "org.gradle.jvm.tasks.Jar"
private const val KOTLIN_COMPILE = "org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile"

private val COMPILERS = listOf("Kotlin", "JavaWithJavac", "Java")

private val GENERATORS = listOf("com.google.devtools.ksp.gradle.KspAATask", "org.jetbrains.kotlin.gradle.internal.KaptTask")
