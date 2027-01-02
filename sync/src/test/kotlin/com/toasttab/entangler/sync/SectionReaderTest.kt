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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class Marked : SectionReader {
    override val id: String = "marked"
    override val owns: List<String> = listOf("com.toasttab.entangler.sync.Marking")

    override fun read(reader: ProjectReader): Section? {
        val mark = reader.project.extensions.findByName("marked") ?: return null
        reader.analysis["mark"] = id
        if (mark != "shared") {
            return section(entry("mark" to mark))
        }
        return object : Section {
            override val shared: Map<String, String> = mapOf("one" to "{}")

            override fun entry(graph: TaskGraph): Entry =
                entry("checked" to graph.checked.toList())
        }
    }
}

abstract class MarkingTask : DefaultTask()

class SectionReaderTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary)
    private val project = checkout.project

    @Test
    fun `stores a classpath reader's section under its id in the model`() {
        project.extensions.add("marked", "here")

        val model = checkout.reader().read()

        assertThat(parsed(model.project).at("sections")).containsExactly("marked", mapOf("mark" to "here"))
        assertThat(model.shared).isEmpty()
    }

    @Test
    fun `populates sections once tasks are known and stores shared data under each section's id`() {
        project.extensions.add("marked", "shared")
        project.tasks.register("mark")
        project.tasks.register("check") { it.dependsOn("mark") }

        val model = checkout.reader().read()

        assertThat(parsed(model.project).at("sections").at("marked")["checked"]).isEqualTo(listOf("check", "mark"))
        assertThat(parsed(model.project).at("tasks")).containsExactly("mark", listOf("marked"), "check", listOf("marked"))
        assertThat(model.shared).containsExactly("marked", mapOf("one" to "{}"))
    }

    @Test
    fun `skips creating reader-owned tasks when tracing dependencies`() {
        project.extensions.add("marked", "here")
        project.tasks.register("mark")
        project.tasks.register("owned", MarkingTask::class.java) { it.dependsOn("mark") }
        project.tasks.register("other") { it.dependsOn("mark") }

        assertThat(parsed(checkout.reader().read().project).at("tasks").keys).containsExactly("mark", "other")
    }
}
