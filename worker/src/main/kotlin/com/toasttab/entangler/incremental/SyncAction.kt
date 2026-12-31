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

package com.toasttab.entangler.incremental

import com.toasttab.entangler.analyzer.api.sha256
import org.gradle.tooling.BuildAction
import org.gradle.tooling.BuildController
import org.gradle.tooling.model.gradle.BasicGradleProject
import java.lang.management.ManagementFactory
import java.nio.file.Path

internal interface ProjectModel {
    val json: String

    val shared: Map<String, String>

    val built: Long
}

internal const val PROJECT = "project "

internal const val SHARED = "shared "

internal const val BUILT = "built "

internal const val DAEMON = "daemon"

internal const val DAEMON_STARTED = "daemon started"

internal const val AGENT_MARKER = "entangler.gradle.agent"

internal const val STABLE_KEY = "entangler.stable-key"

internal fun actionKey(owner: Path): String {
    val classes =
        listOf(SyncAction::class.java, FetchAction::class.java, ProjectModel::class.java).joinToString(" ") { type ->
            val bytes = type.getResourceAsStream("${type.simpleName}.class")?.use { it.readBytes() } ?: ByteArray(0)
            sha256(bytes)
        }
    return "$STABLE_KEY ${sha256("$owner $classes")}"
}

internal const val UNMARKED = "entangler: this Gradle daemon's agent marker is not the one expected, it is: "

/**
 * Check the daemon's marker against [agents] before requesting any models. Gradle can cache incorrect models without the expected agent, and a
 * failed action stores nothing.
 */
internal class SyncAction(
    private val agents: ArrayList<String>,
    val key: String
) : BuildAction<HashMap<String, String>> {
    override fun execute(controller: BuildController): HashMap<String, String> {
        val marker = System.getProperty(AGENT_MARKER)
        check(marker in agents) { UNMARKED + marker }
        val fetches = ArrayList<FetchAction>()
        for (project in controller.buildModel.projects) {
            fetches.add(FetchAction(project))
        }
        val result = HashMap<String, String>()
        result[DAEMON] = ProcessHandle.current().pid().toString()
        result[DAEMON_STARTED] = ManagementFactory.getRuntimeMXBean().startTime.toString()
        for (fetched in controller.run(fetches)) {
            var index = 0
            while (index < fetched.size) {
                result.putIfAbsent(fetched[index], fetched[index + 1])
                index += 2
            }
        }
        return result
    }
}

internal class FetchAction(
    private val project: BasicGradleProject
) : BuildAction<ArrayList<String>> {
    override fun execute(controller: BuildController): ArrayList<String> {
        val model = controller.getModel(project, ProjectModel::class.java)
        val entries = ArrayList<String>()
        entries.add(PROJECT + project.path)
        entries.add(model.json)
        entries.add(BUILT + project.path)
        entries.add(model.built.toString())
        for (held in model.shared.entries) {
            entries.add(SHARED + held.key)
            entries.add(held.value)
        }
        return entries
    }
}
