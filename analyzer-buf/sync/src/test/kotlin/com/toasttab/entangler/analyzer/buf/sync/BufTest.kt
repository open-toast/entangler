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

import build.buf.gradle.LintTask
import build.buf.gradle.WriteWorkspaceYamlTask
import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.sync.Checkout
import com.toasttab.entangler.sync.at
import com.toasttab.entangler.sync.sha256
import org.gradle.api.Task
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile

private const val RULES = "version: v2\nlint:\n  use:\n    - STANDARD\n"

class BufTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary.resolve("checkout").createDirectories())
    private val project = checkout.project
    private val exe = temporary.resolve("buf.exe").createFile().toRealPath().toFile()

    private fun lint(protobuf: Boolean, v1: Boolean = false, config: File? = checkout.file("buf.yaml", RULES)) {
        project.tasks.register("bufLint", LintTask::class.java) {
            it.bufExecutable.from(exe)
            it.bufConfigFile.set(project.provider { config })
            it.hasWorkspace.set(false)
            it.hasProtobufGradlePlugin.set(protobuf)
            it.v1SyntaxOnly.set(v1)
            it.candidateProtoDirs.from("src/main/proto")
        }
    }

    private fun formatTasks(enabled: Boolean) {
        project.tasks.register("bufFormatCheck", Task::class.java) { it.enabled = enabled }
        project.tasks.register("bufFormatApply", Task::class.java)
    }

    @Test
    fun `with only the buf plugin, reports the executable, config and whether buf checks formatting`() {
        lint(protobuf = false)
        formatTasks(enabled = true)

        val reported = checkout.reported()

        assertThat(reported.at("sections")["buf"]).isEqualTo(
            mapOf(
                "dir" to "",
                "modules" to emptyList<Any>(),
                "exe" to exe.path,
                "config" to "buf.yaml",
                "configHash" to sha256(RULES.toByteArray()),
                "format" to true,
                "workspaceFile" to false
            )
        )
        assertThat(reported.at("tasks").keys).containsExactly("bufLint", "bufFormatCheck", "bufFormatApply")
    }

    @Test
    fun `reports disabled buf formatting and lists only the lint task as running buf`() {
        lint(protobuf = false, config = null)
        formatTasks(enabled = false)

        val reported = checkout.reported()

        assertThat(reported.at("sections").at("buf")["format"]).isEqualTo(false)
        assertThat(reported.at("sections").at("buf").keys).containsNoneOf("config", "configHash")
        assertThat(reported.at("tasks").keys).containsExactly("bufLint")
    }

    @Test
    fun `reports the protobuf plugin's workspace using its module names for each directory`() {
        lint(protobuf = true)
        formatTasks(enabled = false)
        project.tasks.register("writeWorkspaceYaml", WriteWorkspaceYamlTask::class.java) {
            it.candidateProtoDirs.from("src/main/proto", "build/extracted-include-protos/main")
        }

        val buf = checkout.reported().at("sections").at("buf")

        assertThat(buf["modules"]).isEqualTo(
            listOf(
                mapOf("dir" to "src/main/proto", "name" to "src-main-proto", "linted" to true),
                mapOf("dir" to "build/extracted-include-protos/main", "name" to "build-extracted-include-protos-main", "linted" to false)
            )
        )
        assertThat(buf["workspace"]).isEqualTo("rules of buf.yaml\nmodule src-main-proto\nmodule build-extracted-include-protos-main\n")
    }

    @Test
    fun `marks buf as unread if buf is too old to read the workspace or the format task is missing`() {
        lint(protobuf = true, v1 = true)
        formatTasks(enabled = true)
        val other = checkout.child("other")
        other.tasks.register("bufLint", LintTask::class.java) { it.bufExecutable.from(exe) }

        val old = checkout.reported()
        val bare = checkout.reported(other)

        assertThat(old.at("sections").at("buf")["unable"] as String).contains("older than 1.32.0")
        assertThat(old.at("tasks")).isEmpty()
        assertThat(bare.at("sections").at("buf")["dir"]).isEqualTo("other")
        assertThat(bare.at("sections").at("buf")["unable"] as String).contains("bufFormatCheck")
    }

    @Test
    fun `offline sync reports an unsupported buf workspace as unread when network access cannot help`() {
        lint(protobuf = true, v1 = true)
        formatTasks(enabled = true)
        project.gradle.startParameter.isOffline = true

        val old = checkout.reported()

        assertThat(old.at("sections").at("buf")["unable"] as String).contains("older than 1.32.0")
        assertThat(old.at("tasks")).isEmpty()
    }

    @Test
    fun `ignores buf tasks by name alone when the buf plugin is absent`() {
        project.tasks.register("bufLint", Task::class.java)

        assertThat(checkout.reported().at("sections")["buf"]).isNull()
    }
}
