package com.toasttab.entangler.sync

import org.gradle.api.Task
import org.gradle.api.file.FileCollection
import org.gradle.api.provider.Provider
import java.io.File

private const val BUF_LINT = "bufLint"
private const val BUF_FORMAT_CHECK = "bufFormatCheck"
private const val BUF_FORMAT_APPLY = "bufFormatApply"

internal fun ProjectReader.buf(): Entry? {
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
        lintTask.javaClass.classLoader.loadClass("build.buf.gradle.ProtobufGradlePluginSupportKt").methods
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
