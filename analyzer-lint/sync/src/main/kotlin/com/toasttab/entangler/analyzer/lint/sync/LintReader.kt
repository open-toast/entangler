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

package com.toasttab.entangler.analyzer.lint.sync

import com.toasttab.entangler.sync.Entry
import com.toasttab.entangler.sync.ProjectReader
import com.toasttab.entangler.sync.Section
import com.toasttab.entangler.sync.SectionReader
import com.toasttab.entangler.sync.TaskGraph
import com.toasttab.entangler.sync.android
import com.toasttab.entangler.sync.entry
import com.toasttab.entangler.sync.read
import com.toasttab.entangler.sync.readOrNull
import groovy.lang.GroovySystem
import org.codehaus.groovy.ast.builder.AstBuilder
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileCollection
import java.io.File
import java.net.URI

private const val LINT = "lint"
private val ANALYZING = setOf("AndroidLintTask", "AndroidLintTextOutputTask", "AndroidLintGlobalTask", "AndroidLintAnalysisTask")
private val REWRITING = listOf("lintFix", "updateLintBaseline")

private val RUNNING = listOf("AndroidLintAnalysisTask", "AndroidLintTask")

private const val LINT_TOOL = "androidLintTool"

private const val LINT_CHECKS = "lintChecks"

private val ARTIFACT_TYPE = Attribute.of("artifactType", String::class.java)

/** A reader for the project's Android lint version, settings, checks and runtime jars. */
class LintReader : SectionReader {
    override val id: String = LINT

    override fun read(reader: ProjectReader): Section? {
        val compilation = reader.compilation
        val lintTypes = compilation.tasks
        for ((name, type) in lintTypes) {
            if (type.substringAfterLast('.') in ANALYZING && REWRITING.none(name::startsWith)) {
                reader.analysis[name] = LINT
            }
        }
        if (lintTypes.isEmpty()) {
            return null
        }
        val dsl = reader.dsl()
        val model =
            entry(
                "agp" to reader.agp(lintTypes.keys.first()),
                "version" to reader.project.providers.gradleProperty("android.experimental.lint.version").orNull,
                "config" to reader.setting(dsl, "lintConfig"),
                "baseline" to reader.setting(dsl, "baseline"),
                "dependencies" to checksDependencies(dsl),
                "groovy" to GROOVY
            )
        try {
            model["checks"] = reader.checks().map(reader::rel)
            model["classpath"] = reader.tool(lintTypes).map(reader::rel)
        } catch (failure: Exception) {
            model["unable"] = reader.unable(failure)
        }
        return Lint(model, compilation.usual, compilation.analyzed)
    }
}

private class Lint(
    private val model: Entry,
    private val usual: List<String>,
    private val variants: List<String>
) : Section {
    override fun entry(graph: TaskGraph): Entry {
        model["variants"] =
            graph.tasks
                .filterValues { it == listOf(LINT) }
                .keys
                .associateWith { task ->
                    graph.leaves(task).flatMap { leaf -> if (leaf == LINT) usual else variants.filter { leaf.contains(it) } }.distinct()
                }
                .filterValues { it.isNotEmpty() }
        return model
    }
}

private fun ProjectReader.tool(lintTypes: Map<String, String>): Set<File> {
    val running = lintTypes.filterValues { type -> RUNNING.any { type.endsWith(".$it") } }.keys.sorted()
    val held = running.firstNotNullOfOrNull { name -> task(name).readOrNull<Any>("lintTool")?.read<FileCollection>("classpath") }
    return (held ?: project.configurations.findByName(LINT_TOOL))?.files.orEmpty()
}

private fun ProjectReader.checks(): Set<File> =
    project.configurations
        .findByName(LINT_CHECKS)
        ?.incoming
        ?.artifactView { view -> view.attributes { it.attribute(ARTIFACT_TYPE, "jar") } }
        ?.files
        ?.files
        .orEmpty()

private val GROOVY: List<String> =
    listOf(GroovySystem::class.java, AstBuilder::class.java)
        .mapNotNull { type ->
            val held = type.getResource("/${type.name.replace('.', '/')}.class")?.toString().orEmpty()
            held
                .takeIf { it.startsWith(IN_JAR) }
                ?.substringBefore("!/")
                ?.let { runCatching { File(URI(it.removePrefix("jar:"))).path }.getOrNull() }
        }
        .distinct()

private const val IN_JAR = "jar:file:"

private fun ProjectReader.agp(task: String): String? =
    try {
        classes.getValue(task).classLoader.loadClass("com.android.Version").getField("ANDROID_GRADLE_PLUGIN_VERSION").get(null) as String?
    } catch (_: Exception) {
        null
    }

private fun ProjectReader.dsl(): Any? =
    android()?.readOrNull<Any>("lint") ?: project.extensions.findByName("lint")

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
