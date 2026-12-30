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

import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import java.io.File

private const val LINT_TASKS = "com.android.build.gradle.internal.lint."
private val RESOURCE_CLASSES =
    listOf(
        "com.android.build.gradle.internal.res.GenerateLibraryRFileTask",
        "com.android.build.gradle.internal.res.LinkApplicationAndroidResourcesTask"
    )
private const val ANALYSIS = "lintAnalyze"

/**
 * The lint models and compile classpaths that describe a project's compile dependencies. The compile classpaths fill in
 * details the Android Gradle plugin may omit from its lint models.
 *
 * @property tasks the type of each lint task the Android Gradle plugin registered in the project, keyed by task name
 * @property usual the variants the project's `lint` task checks. Their tasks and classpaths take precedence.
 * @property analyzed the variants lint analyzes, as spelled in the names of variant-specific tasks
 * @property entry the project's model entry, or null if the plugin registered no lint tasks
 */
class Compilation(
    val tasks: Map<String, String>,
    val usual: List<String>,
    val analyzed: List<String>,
    val entry: Entry?
)

internal fun ProjectReader.compilation(): Compilation {
    val lintTypes = types.filter { (name, type) -> type.startsWith(LINT_TASKS) && "Vital" !in name }
    if (lintTypes.isEmpty()) {
        return Compilation(lintTypes, emptyList(), emptyList(), null)
    }
    val usual =
        if (lintTypes["lint"]?.endsWith(".AndroidLintGlobalTask") == true) {
            needs(task("lint")).names.map { it.removePrefix("lint") }.filter { it.isNotEmpty() }
        } else {
            emptyList()
        }
    val models =
        lintTypes.mapNotNull { (name, type) ->
            try {
                when {
                    type.endsWith(".LintModelWriterTask") -> LintModel(usual, 0, name, directory(name, "outputDirectory"))
                    type.endsWith(".AndroidLintAnalysisTask") -> LintModel(usual, 1, name, directory(name, "lintModelDirectory"))
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }
    val variants = variants(usual)
    val directories = models.sortedWith(compareBy({ it.unusual }, { it.kind }, { it.task })).map { it.directory }.distinct()
    return Compilation(
        lintTypes,
        usual,
        lintTypes.filterValues { it.endsWith(".AndroidLintAnalysisTask") }.keys.map { it.removePrefix(ANALYSIS) }.filter { it.isNotEmpty() },
        entry(
            "models" to directories,
            "writers" to models.filter { it.kind == 0 }.sortedWith(compareBy({ it.unusual }, { it.task })).map { it.task },
            "libraries" to libraries(variants, kinds(variants), directories),
            "apart" to apart(variants, lintTypes),
            "resources" to resources()
        )
    )
}

private fun ProjectReader.resources(): Entry? {
    val reported = entry()
    classes.filterValues { type -> RESOURCE_CLASSES.any { implements(type, it) } }.keys.sorted().forEach { name ->
        try {
            val task = task(name)
            val jar = task.read<Provider<FileSystemLocation>>("rClassOutputJar").orNull?.asFile ?: return@forEach
            reported[rel(jar)] =
                entry(
                    "task" to name,
                    "variant" to task.read<String>("variantName"),
                    "transitive" to (task.readOrNull<Provider<Boolean>>("nonTransitiveRClass")?.orNull == false)
                )
        } catch (_: Exception) {
            return@forEach
        }
    }
    return reported.takeIf { it.isNotEmpty() }
}

private class LintModel(
    usual: List<String>,
    val kind: Int,
    val task: String,
    val directory: String
) {
    val unusual = if (usual.any { task.lowercase().contains(it.lowercase()) }) 0 else 1
}

private fun ProjectReader.variants(usual: List<String>): List<String> =
    if (android() != null) usual.map { it.replaceFirstChar(Char::lowercase) } + "debug" else listOf("")

private fun ProjectReader.kinds(variants: List<String>): List<String> {
    val held = File(project.projectDir, "src").list().orEmpty()
    return project.configurations.names
        .flatMap { name ->
            variants.mapNotNull { variant ->
                name
                    .takeIf { it.startsWith(variant) && it.endsWith(COMPILE_CLASSPATH) }
                    ?.removePrefix(variant)
                    ?.removeSuffix(COMPILE_CLASSPATH)
                    ?.replaceFirstChar(Char::lowercase)
            }
        }
        .filter { kind -> kind.isNotEmpty() && kind != UNIT_TESTS && held.any { it.startsWith(kind) } }
        .distinct()
        .sorted()
}

private fun ProjectReader.libraries(variants: List<String>, kinds: List<String>, directories: List<String>): Entry? {
    val written = directories.maxOfOrNull { File(File(checkout, it), "module.xml").lastModified() } ?: 0
    val stale = written < project.buildFile.lastModified()
    if (!stale && kinds.isEmpty()) {
        return null
    }
    val android = android() != null

    fun jars(suffix: String): List<String> =
        variants
            .firstNotNullOfOrNull { project.configurations.findByName((it + suffix).replaceFirstChar(Char::lowercase)) }
            ?.let { configuration ->
                try {
                    fun artifacts(type: String): Set<File> =
                        configuration.incoming
                            .artifactView { view ->
                                view.isLenient = true
                                view.componentFilter { it is ModuleComponentIdentifier }
                                view.attributes { it.attribute(ARTIFACT_TYPE, type) }
                            }
                            .files
                            .files

                    val projects =
                        configuration.incoming.resolutionResult.allComponents
                            .mapNotNull { it.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" && it.projectPath != project.path }
                            .map { "project:${it.projectPath}" }
                    val fixtures =
                        configuration.incoming.resolutionResult.allDependencies
                            .filterIsInstance<ResolvedDependencyResult>()
                            .filter { dependency -> dependency.resolvedVariant.capabilities.any { it.name.endsWith(TEST_FIXTURES) } }
                            .mapNotNull { it.selected.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" }
                            .map { "$FIXTURES${it.projectPath}" }
                            .distinct()
                    val jars = artifacts(if (android) "android-classes-jar" else "jar").map { it.path }
                    val checks = if (android) artifacts("android-lint").map { "lint:${it.path}" } else emptyList()
                    projects + fixtures + jars + checks
                } catch (_: Exception) {
                    null
                }
            }
            .orEmpty()
    val reported = entry()
    if (stale) {
        reported["main"] = jars("CompileClasspath")
        reported["test"] = jars("UnitTestCompileClasspath").ifEmpty { jars("TestCompileClasspath") }
    }
    kinds.forEach { reported[it] = jars(it.replaceFirstChar(Char::uppercase) + "CompileClasspath") }
    return reported
}

private fun ProjectReader.apart(variants: List<String>, lintTypes: Map<String, String>): Entry? {
    if (android() == null) {
        return null
    }
    val configurations = project.configurations
    val from = variants.firstOrNull { configurations.findByName(it + COMPILE_CLASSPATH) != null } ?: return null
    val others =
        lintTypes
            .filter { (name, type) -> type.endsWith(".AndroidLintAnalysisTask") && lintTypes[name.replaceFirst(ANALYSIS, "lint")] != null }
            .keys
            .map { it.removePrefix(ANALYSIS) }
            .filter { it.isNotEmpty() && !it.equals(from, ignoreCase = true) }
            .sorted()
    val reported = entry("from" to from)
    for ((kind, suffix) in APART) {
        val usual = configurations.findByName(from + suffix) ?: continue
        val differing = entry()
        for (other in others) {
            val compiled = configurations.findByName(other.replaceFirstChar(Char::lowercase) + suffix) ?: continue
            if (declaredAlike(usual, compiled)) {
                continue
            }
            val difference =
                try {
                    difference(usual, compiled)
                } catch (_: Exception) {
                    null
                }
            if (difference != null) {
                differing[other] = difference
            }
        }
        if (differing.isNotEmpty()) {
            reported[kind] = differing
        }
    }
    return reported.takeIf { it.size > 1 }
}

private fun declaredAlike(one: Configuration, other: Configuration): Boolean {
    val shared = one.hierarchy.intersect(other.hierarchy)
    return (one.hierarchy + other.hierarchy).none { it !in shared && it.dependencies.isNotEmpty() }
}

private fun ProjectReader.difference(usual: Configuration, other: Configuration): Entry? {
    val mine = components(usual) ?: return null
    val theirs = components(other) ?: return null
    val lacks = only(usual, mine - theirs)
    val has = only(other, theirs - mine)
    return if (lacks.isEmpty() && has.isEmpty()) null else entry("lacks" to lacks, "has" to has)
}

private fun ProjectReader.components(configuration: Configuration): Set<String>? {
    val resolved = configuration.incoming.resolutionResult
    if (resolved.allDependencies.any { it is UnresolvedDependencyResult }) {
        return null
    }
    return resolved.allComponents.mapNotNullTo(mutableSetOf()) { component ->
        when (val id = component.id) {
            is ProjectComponentIdentifier -> "$PROJECT${id.projectPath}".takeIf { id.build.buildPath == ":" && id.projectPath != project.path }
            is ModuleComponentIdentifier -> "$LIBRARY${id.group}:${id.module}"
            else -> null
        }
    }
}

private fun only(configuration: Configuration, components: Set<String>): List<String> {
    if (components.isEmpty()) {
        return emptyList()
    }
    val jars =
        configuration.incoming
            .artifactView { view ->
                view.isLenient = true
                view.componentFilter { it is ModuleComponentIdentifier && "$LIBRARY${it.group}:${it.module}" in components }
                view.attributes { it.attribute(ARTIFACT_TYPE, ANDROID_CLASSES) }
            }
            .files
            .files
    return components.sorted() + jars.map { it.path }
}

private const val COMPILE_CLASSPATH = "CompileClasspath"
private const val PROJECT = "project:"
private const val FIXTURES = "fixtures:"
internal const val TEST_FIXTURES = "-test-fixtures"
private const val LIBRARY = "library:"
private const val ANDROID_CLASSES = "android-classes-jar"

private val APART = mapOf("main" to COMPILE_CLASSPATH, "test" to "UnitTest$COMPILE_CLASSPATH")

private const val UNIT_TESTS = "test"

private val ARTIFACT_TYPE = Attribute.of("artifactType", String::class.java)

private fun ProjectReader.directory(task: String, property: String): String =
    rel(task(task).read<Provider<FileSystemLocation>>(property).get().asFile)

/** Returns the project's `android` extension, or null for a non-Android project. */
fun ProjectReader.android(): Any? =
    project.extensions.findByName("android")
