package com.toasttab.entangler.sync

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.FileCollection
import org.gradle.api.file.FileSystemLocation
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.util.PatternFilterable

private const val DETEKT_TASK = "dev.detekt.gradle.Detekt"

internal fun ProjectReader.detektTasks(): List<Entry> =
    types.filterValues { it == DETEKT_TASK }.keys.map { name ->
        val detekt = task(name)
        entry(
            "name" to name,
            "typed" to detekt.read<ConfigurableFileCollection>("libraries").from.isNotEmpty(),
            "configs" to detekt.read<FileCollection>("config").files.map(::rel),
            "baseline" to detekt.read<Provider<FileSystemLocation>>("baseline").orNull?.asFile?.let(::rel),
            "buildUponDefaultConfig" to detekt.read<Provider<Boolean>>("buildUponDefaultConfig").getOrElse(false),
            "jvmTarget" to detekt.read<Provider<String>>("jvmTarget").orNull,
            "sources" to trees(detekt.field("sourceFiles")),
            "includes" to (detekt as PatternFilterable).includes.toList(),
            "excludes" to detekt.excludes.toList()
        )
    }.filter { (it["sources"] as List<*>).isNotEmpty() }

internal fun ProjectReader.detekt(tasks: List<Entry>): Entry =
    entry(
        "version" to project.extensions.findByName("detekt")?.read<Provider<String>?>("toolVersion")?.orNull,
        "plugins" to declared(project.configurations.findByName("detektPlugins")),
        "tasks" to tasks
    )
