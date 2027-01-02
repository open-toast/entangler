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

import com.google.common.truth.Truth.assertThat
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.tooling.provider.model.ToolingModelBuilderRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.time.InstantSource
import kotlin.io.path.createDirectories

class ModelPluginTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary.resolve("checkout").createDirectories())
    private val out = temporary.resolve("reported").createDirectories().toRealPath().toFile()

    init {
        System.setProperty("entangler.root", checkout.root.path)
        System.setProperty("entangler.out", out.path)
    }

    @AfterEach
    fun forget() {
        System.clearProperty("entangler.root")
        System.clearProperty("entangler.out")
    }

    private fun task(project: Project): ModelTask {
        Register().execute(project)
        return project.tasks.named(TASK, ModelTask::class.java).get()
    }

    @Test
    fun `each project's task writes its report under the project path`() {
        val other = task(checkout.child("other"))
        val root = task(checkout.project)

        other.write()
        root.write()

        assertThat(root.target.get().asFile).isEqualTo(File(out, "%.json"))
        assertThat(other.target.get().asFile).isEqualTo(File(out, "%other.json"))
        assertThat(parsed(File(out, "%.json").readText())["path"]).isEqualTo(":")
        assertThat(parsed(File(out, "%other.json").readText())["dir"]).isEqualTo("other")
        assertThat(File(out, "shared").exists()).isFalse()
    }

    @Test
    fun `only the root task writes the daemon marker set by the worker's agent`() {
        System.setProperty(AGENT_MARKER, "7")
        try {
            val other = task(checkout.child("other"))
            val root = task(checkout.project)

            other.write()
            assertThat(File(out, DAEMON_AGENT).exists()).isFalse()
            assertThat(File(out, DAEMON).exists()).isFalse()
            root.write()
            val daemon = File(out, DAEMON).readText().split(' ')

            assertThat(File(out, DAEMON_AGENT).readText()).isEqualTo("7")
            assertThat(File(out, "%.json").readText()).doesNotContain("\"7\"")
            assertThat(daemon.first().toLong()).isEqualTo(ProcessHandle.current().pid())
            assertThat(daemon.last().toLong()).isEqualTo(ProcessHandle.current().info().startInstant().get().toEpochMilli())
            assertThat(daemon).hasSize(2)
        } finally {
            System.clearProperty(AGENT_MARKER)
        }
    }

    @Test
    fun `the root task records an absent marker when the daemon has no agent`() {
        task(checkout.project).write()

        assertThat(File(out, DAEMON_AGENT).readText()).isEmpty()
    }

    @Test
    fun `the Tooling API model matches the project's task output`() {
        checkout.project.extensions.add("marked", "shared")
        val task = task(checkout.project)
        val builder = (checkout.project as ProjectInternal).services.get(ToolingModelBuilderRegistry::class.java).getBuilder(MODEL)

        val model = builder.buildAll(MODEL, checkout.project) as ReportedModel

        assertThat(model.json).isEqualTo(task.model.get())
        val at = Instant.parse("2026-01-02T03:04:05Z")
        val timed = ModelBuilder(InstantSource.fixed(at)).buildAll(MODEL, checkout.project) as ReportedModel

        assertThat(model.shared).isEqualTo(task.shared.get())
        assertThat(timed.built).isEqualTo(at.toEpochMilli())
        assertThat(timed.json).isEqualTo(model.json)
        assertThat(ModelBuilder(InstantSource.system()).canBuild("another.Model")).isFalse()
    }

    @Test
    fun `writes shared project data under each section id`() {
        checkout.project.extensions.add("marked", "shared")
        val task = task(checkout.project)

        task.write()

        assertThat(task.shared.get()).containsExactly("marked/one", "{}")
        assertThat(File(out, "shared/marked/one.json").readText()).isEqualTo("{}")
    }

    @Test
    fun `only the first project to report shared section data writes it`() {
        val task = task(checkout.project)
        task.shared.set(mapOf("steps/kept" to "from this project", "steps/new" to "also from this project"))
        File(out, "shared/steps").mkdirs()
        File(out, "shared/steps/kept.json").writeText("from an earlier project")

        task.write()

        assertThat(File(out, "shared/steps/kept.json").readText()).isEqualTo("from an earlier project")
        assertThat(File(out, "shared/steps/new.json").readText()).isEqualTo("also from this project")
    }
}
