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

import groovy.lang.GroovySystem
import org.codehaus.groovy.ast.builder.AstBuilder
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import java.io.File
import java.net.URI

private const val LINT_TASKS = "com.android.build.gradle.internal.lint."
private val ANALYZING = setOf("AndroidLintTask", "AndroidLintTextOutputTask", "AndroidLintGlobalTask", "AndroidLintAnalysisTask")
private val REWRITING = listOf("lintFix", "updateLintBaseline")
private const val ANALYSIS = "lintAnalyze"

private val RUNNING = listOf("AndroidLintAnalysisTask", "AndroidLintTask")

private const val LINT_TOOL = "androidLintTool"

internal class Lint(
    val model: Entry,
    val usual: List<String>,
    val variants: List<String>
) {
    fun followed(graph: TaskGraph): Map<String, List<String>> =
        graph.tasks.filterValues { it == listOf("lint") }.keys.associateWith { task ->
            graph.leaves(task).flatMap { leaf -> if (leaf == "lint") usual else variants.filter { leaf.contains(it) } }.distinct()
        }.filterValues { it.isNotEmpty() }
}

internal fun ProjectReader.lint(): Lint? {
    val lintTypes = types.filter { (name, type) -> type.startsWith(LINT_TASKS) && "Vital" !in name }
    for ((name, type) in lintTypes) {
        if (type.substringAfterLast('.') in ANALYZING && REWRITING.none(name::startsWith)) {
            analysis[name] = "lint"
        }
    }
    if (lintTypes.isEmpty()) {
        return null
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
    val kinds = kinds(variants)
    val dsl = dsl()
    val directories = models.sortedWith(compareBy({ it.unusual }, { it.kind }, { it.task })).map { it.directory }.distinct()
    val model =
        entry(
            "agp" to agp(lintTypes.keys.first()),
            "version" to project.providers.gradleProperty("android.experimental.lint.version").orNull,
            "checks" to declared(project.configurations.findByName("lintChecks")),
            "config" to setting(dsl, "lintConfig"),
            "baseline" to setting(dsl, "baseline"),
            "dependencies" to checksDependencies(dsl),
            "models" to directories,
            "libraries" to libraries(variants, kinds, directories),
            "apart" to apart(variants, lintTypes),
            "groovy" to GROOVY
        )
    try {
        model["classpath"] = tool(lintTypes).map(::rel)
    } catch (failure: Exception) {
        model["unable"] = unable(failure)
    }
    return Lint(
        model,
        usual,
        lintTypes.filterValues { it.endsWith(".AndroidLintAnalysisTask") }.keys.map { it.removePrefix(ANALYSIS) }.filter { it.isNotEmpty() }
    )
}

private fun ProjectReader.tool(lintTypes: Map<String, String>): Set<File> {
    val running = lintTypes.filterValues { type -> RUNNING.any { type.endsWith(".$it") } }.keys.sorted()
    val held = running.firstNotNullOfOrNull { name -> task(name).readOrNull<Any>("lintTool")?.read<FileCollection>("classpath") }
    return (held ?: project.configurations.findByName(LINT_TOOL))?.files.orEmpty()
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
    return project.configurations.names.flatMap { name ->
        variants.mapNotNull { variant ->
            name.takeIf { it.startsWith(variant) && it.endsWith(COMPILE_CLASSPATH) }
                ?.removePrefix(variant)?.removeSuffix(COMPILE_CLASSPATH)?.replaceFirstChar(Char::lowercase)
        }
    }.filter { kind -> kind.isNotEmpty() && kind != UNIT_TESTS && held.any { it.startsWith(kind) } }.distinct().sorted()
}

private fun ProjectReader.libraries(variants: List<String>, kinds: List<String>, directories: List<String>): Entry? {
    val written = directories.maxOfOrNull { File(File(checkout, it), "module.xml").lastModified() } ?: 0
    val stale = written < project.buildFile.lastModified()
    if (!stale && kinds.isEmpty()) {
        return null
    }
    val android = android() != null

    fun jars(suffix: String): List<String> =
        variants.firstNotNullOfOrNull { project.configurations.findByName((it + suffix).replaceFirstChar(Char::lowercase)) }
            ?.let { configuration ->
                try {
                    fun artifacts(type: String): Set<File> =
                        configuration.incoming.artifactView { view ->
                            view.isLenient = true
                            view.componentFilter { it is ModuleComponentIdentifier }
                            view.attributes { it.attribute(ARTIFACT_TYPE, type) }
                        }.files.files

                    val projects =
                        configuration.incoming.resolutionResult.allComponents.mapNotNull { it.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" && it.projectPath != project.path }
                            .map { "project:${it.projectPath}" }
                    val fixtures =
                        configuration.incoming.resolutionResult.allDependencies.filterIsInstance<ResolvedDependencyResult>()
                            .filter { dependency -> dependency.resolvedVariant.capabilities.any { it.name.endsWith(TEST_FIXTURES) } }
                            .mapNotNull { it.selected.id as? ProjectComponentIdentifier }
                            .filter { it.build.buildPath == ":" && it.projectPath != project.path }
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
        lintTypes.filter { (name, type) -> type.endsWith(".AndroidLintAnalysisTask") && lintTypes[name.replaceFirst(ANALYSIS, "lint")] != null }
            .keys.map { it.removePrefix(ANALYSIS) }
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
        configuration.incoming.artifactView { view ->
            view.isLenient = true
            view.componentFilter { it is ModuleComponentIdentifier && "$LIBRARY${it.group}:${it.module}" in components }
            view.attributes { it.attribute(ARTIFACT_TYPE, ANDROID_CLASSES) }
        }.files.files
    return components.sorted() + jars.map { it.path }
}

private const val COMPILE_CLASSPATH = "CompileClasspath"
private const val PROJECT = "project:"
private const val FIXTURES = "fixtures:"
private const val TEST_FIXTURES = "-test-fixtures"
private const val LIBRARY = "library:"
private const val ANDROID_CLASSES = "android-classes-jar"

private val APART = mapOf("main" to COMPILE_CLASSPATH, "test" to "UnitTest$COMPILE_CLASSPATH")

private const val UNIT_TESTS = "test"

private val ARTIFACT_TYPE = Attribute.of("artifactType", String::class.java)

private val GROOVY: List<String> =
    listOf(GroovySystem::class.java, AstBuilder::class.java).mapNotNull { type ->
        val held = type.getResource("/${type.name.replace('.', '/')}.class")?.toString().orEmpty()
        held.takeIf { it.startsWith(IN_JAR) }?.substringBefore("!/")?.let { runCatching { File(URI(it.removePrefix("jar:"))).path }.getOrNull() }
    }.distinct()

private const val IN_JAR = "jar:file:"

private fun ProjectReader.directory(task: String, property: String): String =
    rel(task(task).read<Provider<FileSystemLocation>>(property).get().asFile)

private fun ProjectReader.agp(task: String): String? =
    try {
        classes.getValue(task).classLoader.loadClass("com.android.Version").getField("ANDROID_GRADLE_PLUGIN_VERSION").get(null) as String?
    } catch (_: Exception) {
        null
    }

private fun ProjectReader.dsl(): Any? =
    android()?.readOrNull<Any>("lint") ?: project.extensions.findByName("lint")

private fun ProjectReader.android(): Any? =
    project.extensions.findByName("android")

private fun checksDependencies(dsl: Any?): Boolean =
    try {
        dsl?.readOrNull<Boolean>("checkDependencies") == true
    } catch (_: Exception) {
        false
    }

private fun ProjectReader.setting(dsl: Any?, name: String): String? =
    try {
        dsl?.read<File?>(name)?.let(::rel)
    } catch (_: Exception) {
        null
    }
