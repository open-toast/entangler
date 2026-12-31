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

import com.google.common.truth.Truth.assertThat
import org.gradle.tooling.BuildAction
import org.gradle.tooling.BuildController
import org.gradle.tooling.model.gradle.BasicGradleProject
import org.gradle.tooling.model.gradle.GradleBuild
import org.gradle.tooling.model.internal.ImmutableDomainObjectSet
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.lang.management.ManagementFactory
import java.lang.reflect.Proxy
import java.nio.file.Path

private inline fun <reified T> standIn(crossinline answer: (String, List<Any?>) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, arguments ->
        when (method.name) {
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === arguments.single()
            else -> answer(method.name, arguments.orEmpty().toList())
        }
    } as T

private fun project(path: String): BasicGradleProject =
    standIn { _, _ -> path }

private class Reported(
    override val json: String,
    override val shared: Map<String, String>,
    override val built: Long = 7,
) : ProjectModel

private fun controller(models: Map<String, ProjectModel>): BuildController {
    val build = standIn<GradleBuild> { _, _ -> ImmutableDomainObjectSet.of(models.keys.map(::project)) }
    lateinit var controller: BuildController
    controller =
        standIn { method, arguments ->
            when (method) {
                "getBuildModel" -> build
                "run" -> (arguments.single() as Collection<*>).map { (it as BuildAction<*>).execute(controller) }
                else -> models.getValue((arguments.first() as BasicGradleProject).path)
            }
        }
    return controller
}

class SyncActionTest {
    private val before: String? = System.getProperty(AGENT_MARKER)

    @BeforeEach
    fun `set the daemon's agent marker`() {
        System.setProperty(AGENT_MARKER, "1")
    }

    @AfterEach
    fun `restore the original agent marker`() {
        if (before == null) {
            System.clearProperty(AGENT_MARKER)
        } else {
            System.setProperty(AGENT_MARKER, before)
        }
    }

    @Test
    fun `keys project models by path and returns shared sections once from the first project to report them`() {
        val models =
            linkedMapOf(
                ":" to Reported("root", mapOf("steps/one" to "from the root")),
                ":app" to Reported("app", mapOf("steps/one" to "from app", "steps/two" to "from app")),
                ":lib" to Reported("lib", emptyMap()),
            )

        val result = SyncAction(arrayListOf("1", "0"), "a key").execute(controller(models))

        assertThat(result)
            .containsExactly(
                "daemon", ProcessHandle.current().pid().toString(),
                "daemon started", ManagementFactory.getRuntimeMXBean().startTime.toString(),
                "project :", "root",
                "built :", "7",
                "project :app", "app",
                "built :app", "7",
                "project :lib", "lib",
                "built :lib", "7",
                "shared steps/one", "from the root",
                "shared steps/two", "from app",
            )
    }

    @Test
    fun `a build with no projects returns no models`() {
        assertThat(SyncAction(arrayListOf("1", "0"), "a key").execute(controller(emptyMap())).keys).containsExactly("daemon", "daemon started")
    }

    @Test
    fun `queries daemons marked with any accepted agent revision`() {
        System.setProperty(AGENT_MARKER, "0")

        assertThat(SyncAction(arrayListOf("1", "0"), "a key").execute(controller(emptyMap())).keys).containsExactly("daemon", "daemon started")
    }

    @Test
    fun `request keys start with the agent's expected prefix and stay stable per installation`() {
        val one = actionKey(Path.of("/settings/one"))

        assertThat(one).startsWith("entangler.stable-key ")
        assertThat(one).hasLength("entangler.stable-key ".length + 64)
        assertThat(actionKey(Path.of("/settings/one"))).isEqualTo(one)
        assertThat(actionKey(Path.of("/settings/two"))).isNotEqualTo(one)
        assertThat(SyncAction(arrayListOf("1"), one).key).isEqualTo(one)
    }

    @Test
    fun `skips model requests if the daemon's agent marker is missing or mismatched`() {
        val asked = controller(mapOf(":" to Reported("root", emptyMap())))

        val other = assertThrows<IllegalStateException> { SyncAction(arrayListOf("2"), "a key").execute(asked) }
        System.clearProperty(AGENT_MARKER)
        val none = assertThrows<IllegalStateException> { SyncAction(arrayListOf("1", "0"), "a key").execute(asked) }

        assertThat(other).hasMessageThat().isEqualTo(UNMARKED + "1")
        assertThat(none).hasMessageThat().isEqualTo(UNMARKED + "null")
    }
}
