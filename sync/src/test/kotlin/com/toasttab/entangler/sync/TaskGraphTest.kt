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
import org.gradle.api.DefaultTask
import org.gradle.api.tasks.Copy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

internal abstract class OwnTask : DefaultTask()

class TaskGraphTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary)
    private val project = checkout.project
    private val tasks = project.tasks

    init {
        tasks.register("detekt", OwnTask::class.java)
        tasks.register("spotlessCheck", OwnTask::class.java)
    }

    private fun graph(): TaskGraph {
        val reader = checkout.reader()
        reader.analysis["detekt"] = "detekt"
        reader.analysis["spotlessCheck"] = "spotless"
        return TaskGraph(reader)
    }

    @Test
    fun `distinguishes analyzer-only tasks from tasks with other actions or dependencies`() {
        tasks.register("analyze", OwnTask::class.java) { it.dependsOn("spotlessCheck", "detekt") }
        tasks.register("verify", OwnTask::class.java) { it.dependsOn("analyze") }
        tasks.register("release", OwnTask::class.java) { it.dependsOn("analyze").doLast { } }
        tasks.register("assemble", OwnTask::class.java)
        tasks.register("build", OwnTask::class.java) { it.dependsOn("verify", "assemble") }
        tasks.register("idle", OwnTask::class.java) { it.dependsOn("assemble") }

        val graph = graph()

        assertThat(graph.tasks).containsExactly(
            "detekt",
            listOf("detekt"),
            "spotlessCheck",
            listOf("spotless"),
            "analyze",
            listOf("detekt", "spotless"),
            "verify",
            listOf("detekt", "spotless")
        )
        assertThat(graph.umbrellas).containsExactly("release", "build")
    }

    @Test
    fun `recognizes task dependencies in all supported forms`() {
        val detekt = tasks.named("detekt")
        tasks.register("byProvider", OwnTask::class.java) { it.dependsOn(detekt) }
        tasks.register("byTask", OwnTask::class.java) { it.dependsOn(detekt.get()) }
        tasks.register("byPath", OwnTask::class.java) { it.dependsOn(":detekt") }
        tasks.register("byCollection", OwnTask::class.java) { it.dependsOn(tasks.matching { task -> task.name == "detekt" }) }
        tasks.register("byList", OwnTask::class.java) { it.dependsOn(listOf("detekt", project.provider { "spotlessCheck" })) }

        val graph = graph()

        assertThat(graph.tasks.keys).containsAtLeast("byProvider", "byTask", "byPath", "byCollection", "byList")
        assertThat(graph.tasks["byList"]).containsExactly("detekt", "spotless").inOrder()
        assertThat(graph.umbrellas).isEmpty()
    }

    @Test
    fun `tasks with cross-project, non-task or unresolved dependencies count as doing more than analysis`() {
        tasks.register("across", OwnTask::class.java) { it.dependsOn("detekt", ":other:compile") }
        tasks.register("unnamed", OwnTask::class.java) { it.dependsOn("detekt", 42) }
        tasks.register("unknown", OwnTask::class.java) { it.dependsOn("detekt", project.provider<String> { error("not known yet") }) }

        val graph = graph()

        assertThat(graph.umbrellas).containsExactly("across", "unnamed", "unknown")
        assertThat(graph.tasks.keys).containsExactly("detekt", "spotlessCheck")
    }

    @Test
    fun `visits each task in a dependency cycle once`() {
        tasks.register("one", OwnTask::class.java) { it.dependsOn("two", "detekt") }
        tasks.register("two", OwnTask::class.java) { it.dependsOn("one") }

        val graph = graph()

        assertThat(graph.umbrellas).containsExactly("one", "two")
    }

    @Test
    fun `a task reached by two paths still runs only analyzers`() {
        tasks.register("shared", OwnTask::class.java) { it.dependsOn("detekt") }
        tasks.register("left", OwnTask::class.java) { it.dependsOn("shared") }
        tasks.register("right", OwnTask::class.java) { it.dependsOn("shared") }
        tasks.register("all", OwnTask::class.java) { it.dependsOn("left", "right") }

        val graph = graph()

        assertThat(graph.tasks.keys).containsAtLeast("shared", "left", "right", "all")
        assertThat(graph.umbrellas).isEmpty()
    }

    @Test
    fun `skips creating plugin tasks that do build work and the sync task itself`() {
        var created = false
        tasks.register("copy", Copy::class.java) {
            created = true
            it.dependsOn("detekt")
        }
        tasks.register(TASK, OwnTask::class.java) {
            created = true
            it.dependsOn("detekt")
        }

        val graph = graph()

        assertThat(created).isFalse()
        assertThat(graph.tasks.keys).containsExactly("detekt", "spotlessCheck")
        assertThat(graph.umbrellas).isEmpty()
    }

    @Test
    fun `omits tasks that fail to initialize`() {
        tasks.register("broken", OwnTask::class.java) { error("cannot be configured") }

        assertThat(graph().umbrellas).isEmpty()
    }

    @Test
    fun `follows indirect dependencies of check through intermediate tasks`() {
        tasks.register("analyze", OwnTask::class.java) { it.dependsOn("detekt") }
        tasks.register("check", OwnTask::class.java) { it.dependsOn("analyze") }

        assertThat(graph().checked).containsExactly("check", "analyze", "detekt")
    }
}
