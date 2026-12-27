package com.toasttab.entangler.sync

import org.gradle.api.DefaultTask
import org.gradle.api.IsolatedAction
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.invocation.Gradle
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import java.io.File

internal const val TASK = "entanglerModel"

/**
 * Gradle plugin applied by an init script when a worker syncs a build. It registers [TASK] in every project. The task writes
 * the project's static analysis configuration to the directory specified by `-Dentangler.out`. Paths inside the checkout
 * specified by `-Dentangler.root` are relative to that checkout. `-Dentangler.stamp` specifies the plugin version.
 */
class ModelPlugin : Plugin<Gradle> {
    override fun apply(gradle: Gradle) {
        gradle.lifecycle.beforeProject(Register())
    }
}

internal class Register : IsolatedAction<Project> {
    override fun execute(project: Project) {
        // Gradle tracks this read even though the value is unused. Changing the plugin version invalidates the configuration cache.
        project.providers.systemProperty("entangler.stamp").orNull
        project.tasks.register(TASK, ModelTask::class.java) { task ->
            val root = project.providers.systemProperty("entangler.root").get()
            val read = lazy { ProjectReader(project, root).read() }
            task.model.set(project.provider { read.value.project })
            task.states.set(project.provider { read.value.states })
            task.target.set(File(project.providers.systemProperty("entangler.out").get(), "${project.path.replace(':', '%')}.json"))
        }
    }
}

/** Gradle task that writes the project model and any Spotless steps it references that no project has written yet. */
abstract class ModelTask : DefaultTask() {
    /** The project's part of the model as JSON. */
    @get:Input
    abstract val model: Property<String>

    /** The Spotless steps referenced by the project's formats, serialized as JSON and keyed by step ID. */
    @get:Input
    abstract val states: MapProperty<String, String>

    /** The output file for the project's part of the model. Spotless steps go in the adjacent `states` directory. */
    @get:OutputFile
    abstract val target: RegularFileProperty

    @TaskAction
    fun write() {
        val file = target.get().asFile
        val directory = File(file.parentFile, "states")
        directory.mkdirs()
        states.get().forEach { (id, state) ->
            val written = File(directory, "$id.json")
            if (!written.exists()) {
                written.writeText(state)
            }
        }
        file.writeText(model.get())
    }
}
