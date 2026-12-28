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

package com.toasttab.entangler.analyzer.buf.sync

import com.toasttab.entangler.sync.Entry
import com.toasttab.entangler.sync.ProjectReader
import com.toasttab.entangler.sync.Section
import com.toasttab.entangler.sync.SectionReader
import com.toasttab.entangler.sync.call
import com.toasttab.entangler.sync.entry
import com.toasttab.entangler.sync.read
import com.toasttab.entangler.sync.section
import com.toasttab.entangler.sync.sha256
import org.gradle.api.Task
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Provider
import java.io.File

private const val BUF_LINT = "bufLint"
private const val BUF_FORMAT_CHECK = "bufFormatCheck"
private const val BUF_FORMAT_APPLY = "bufFormatApply"

/**
 * A reader for the project's buf executable, configuration and format check setting. When the protobuf plugin is present,
 * it also reads the workspace the plugin creates.
 */
class BufReader : SectionReader {
    override val id: String = "buf"

    override fun read(reader: ProjectReader): Section? =
        reader.buf()?.let(::section)
}

private fun ProjectReader.buf(): Entry? {
    if (types[BUF_LINT] != "build.buf.gradle.LintTask") {
        return null
    }
    val buf = entry("dir" to rel(project.projectDir), "modules" to emptyList<Entry>())
    try {
        val lintTask = task(BUF_LINT)
        buf["exe"] = lintTask.read<FileCollection>("bufExecutable").singleFile.path
        val config = lintTask.read<Provider<File>>("bufConfigFile").orNull
        if (config != null) {
            buf["config"] = rel(config)
            buf["configHash"] = sha256(config.readBytes())
        }
        val formats = task(BUF_FORMAT_CHECK).enabled
        buf["format"] = formats
        buf["workspaceFile"] = lintTask.read<Provider<Boolean>>("hasWorkspace").get()
        if (lintTask.read<Provider<Boolean>>("hasProtobufGradlePlugin").get()) {
            check(!lintTask.read<Provider<Boolean>>("v1SyntaxOnly").get()) {
                "the build runs a buf older than 1.32.0, whose workspaces are not read here"
            }
            val modules = modules(lintTask)
            buf["modules"] = modules
            buf["workspace"] = workspace(lintTask, config, modules.map { it["name"] })
        }
        (listOf(BUF_LINT) + if (formats) listOf(BUF_FORMAT_CHECK, BUF_FORMAT_APPLY) else emptyList()).filter(types::containsKey).forEach {
            analysis[it] = "buf"
        }
    } catch (failure: Exception) {
        buf["unable"] = unable(failure)
    }
    return buf
}

private fun ProjectReader.modules(lintTask: Task): List<Entry> {
    val mangle =
        lintTask.javaClass.classLoader
            .loadClass("build.buf.gradle.ProtobufGradlePluginSupportKt")
            .methods
            .first { it.name == "makeMangledRelativizedPathStr" }
    val linted = lintTask.read<FileCollection>("candidateProtoDirs").files
    return task("writeWorkspaceYaml").read<FileCollection>("candidateProtoDirs").files.map {
        entry("dir" to rel(it), "name" to call(mangle, null, lintTask, it), "linted" to (it in linted))
    }
}

private fun workspace(lintTask: Task, config: File?, modules: List<Any?>): Any? {
    val generator = lintTask.javaClass.classLoader.loadClass("build.buf.gradle.BufYamlGenerator")
    val generate = generator.methods.first { it.name == "generate" && it.parameterCount == 2 }
    return call(generate, generator.getDeclaredConstructor().also { it.isAccessible = true }.newInstance(), config, modules)
}
