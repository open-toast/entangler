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

import org.gradle.api.DefaultTask
import org.gradle.api.IsolatedAction
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.invocation.Gradle
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.gradle.tooling.provider.model.ToolingModelBuilder
import org.gradle.tooling.provider.model.ToolingModelBuilderRegistry
import java.io.File
import java.io.Serializable
import java.time.InstantSource
import javax.inject.Inject

internal const val TASK = "entanglerModel"

internal const val AGAIN = "entangler.again."

internal const val MODEL = "com.toasttab.entangler.incremental.ProjectModel"

internal const val AGENT_MARKER = "entangler.gradle.agent"

internal const val DAEMON = "daemon"

internal const val DAEMON_AGENT = "daemon-agent"

/**
 * Gradle plugin applied by an init script when a worker syncs a build. It registers [TASK] in every project. The task writes the project's
 * static analysis configuration to the directory specified by `-Dentangler.out`. Paths inside the checkout specified by `-Dentangler.root` are
 * relative to that checkout. `-Dentangler.stamp` specifies the plugin version. `-Dentangler.again.<path>` identifies a project to read again.
 *
 * The root project's task also writes the worker's Java agent marker to [DAEMON_AGENT] in the output directory. The file is empty if the daemon
 * runs without the agent. Only a task run records the marker. The project model is the same regardless of which daemon wrote it.
 */
class ModelPlugin : Plugin<Gradle> {
    override fun apply(gradle: Gradle) {
        gradle.lifecycle.beforeProject(Register())
    }
}

internal class Register : IsolatedAction<Project> {
    override fun execute(project: Project) {
        // Gradle tracks these reads even though the values are unused. They invalidate the configuration cache when the plugin version changes or the worker requests a refresh for this project.
        project.providers.systemProperty("entangler.stamp").orNull
        project.providers.systemProperty("$AGAIN${project.path}").orNull
        project.objects.newInstance(Builders::class.java).registry.register(ModelBuilder(InstantSource.system()))
        project.tasks.register(TASK, ModelTask::class.java) { task ->
            val root = project.providers.systemProperty("entangler.root").get()
            val read = lazy { ProjectReader(project, root).read() }
            task.model.set(project.provider { read.value.project })
            task.shared.set(
                project.provider { read.value.shared.flatMap { (section, held) -> held.map { (id, json) -> "$section/$id" to json } }.toMap() }
            )
            task.target.set(File(project.providers.systemProperty("entangler.out").get(), "${project.path.replace(':', '%')}.json"))
            if (project.path == ":") {
                task.daemonAgent.set(project.providers.systemProperty(AGENT_MARKER).orNull.orEmpty())
            }
        }
    }
}

internal abstract class Builders
@Inject
constructor(
    val registry: ToolingModelBuilderRegistry
)

internal class ModelBuilder(
    private val clock: InstantSource
) : ToolingModelBuilder {
    override fun canBuild(modelName: String): Boolean =
        modelName == MODEL

    override fun buildAll(modelName: String, project: Project): Any {
        val read = ProjectReader(project, project.providers.systemProperty("entangler.root").get()).read()
        return ReportedModel(
            read.project,
            HashMap(
                read.shared.flatMap { (section, held) ->
                    held.map { (id, json) -> "$section/$id" to json }
                }.toMap()
            ),
            clock.millis(),
        )
    }
}

/**
 * A project's model as sent to the worker through the Tooling API.
 *
 * @property json the project's part of the model as JSON
 * @property shared data shared across projects, keyed by `<section>/<id>`
 * @property built time Gradle read the project, in milliseconds since the epoch. For a cached model, this predates the
 *     current request.
 */
class ReportedModel(
    val json: String,
    val shared: HashMap<String, String>,
    val built: Long,
) : Serializable

/** Gradle task that writes the project model and any shared data its sections reference that no project has written yet. */
abstract class ModelTask : DefaultTask() {
    /** The project's part of the model as JSON. */
    @get:Input
    abstract val model: Property<String>

    /** JSON data the project's sections share with other projects, keyed by `<section>/<id>`. */
    @get:Input
    abstract val shared: MapProperty<String, String>

    /**
     * The Java agent's marker for the root project's Gradle daemon, or an empty value if the daemon has no marker. Unset for
     * all other projects.
     */
    @get:Input
    @get:Optional
    abstract val daemonAgent: Property<String>

    /** The output file for the project's part of the model. Shared data goes in `shared/<section>` alongside the file. */
    @get:OutputFile
    abstract val target: RegularFileProperty

    /**
     * Writes [model] to [target] and saves any missing entries from [shared] alongside it. If [daemonAgent] is set, writes
     * it there along with the daemon's process ID and start time.
     */
    @TaskAction
    fun write() {
        val file = target.get().asFile
        val directory = File(file.parentFile, "shared")
        shared.get().forEach { (id, json) ->
            val written = File(directory, "$id.json")
            if (!written.exists()) {
                written.parentFile.mkdirs()
                written.writeText(json)
            }
        }
        file.writeText(model.get())
        if (daemonAgent.isPresent) {
            File(file.parentFile, DAEMON_AGENT).writeText(daemonAgent.get())
            val process = ProcessHandle.current()
            File(file.parentFile, DAEMON).writeText("${process.pid()} ${process.info().startInstant().map { it.toEpochMilli() }.orElse(0)}")
        }
    }
}
