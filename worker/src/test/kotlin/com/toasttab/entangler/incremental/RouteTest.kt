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
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText

class RouteTest {
    private val places = Places()
    private val build = places.build

    @Test
    fun `uses the Tooling API when the build reports Isolated Projects on a supported Gradle version`() {
        assertThat(places.eligible().declined(build)).isNull()
    }

    @Test
    fun `disabling the Tooling API forces the task regardless of the build report`() {
        places.eligible()
        val off = places.route(enabled = false)
        off.learn(build, places.out, TASK_ROUTE)

        assertThat(off.declined(build)).isEqualTo("setting off")
    }

    @Test
    fun `this worker's first sync of a build runs the task`() {
        places.agent("9.9.4")

        assertThat(places.route().declined(build)).isEqualTo("no sync of this build by this worker has said whether Isolated Projects is active")
    }

    @Test
    fun `builds without Isolated Projects run the task`() {
        places.agent("9.9.4")
        places.reported("9.9.4", isolated = false)
        val route = places.route()
        route.learn(build, places.out, TASK_ROUTE)

        assertThat(route.declined(build)).isEqualTo("Isolated Projects is not active in the build")
    }

    @Test
    fun `unsupported Gradle versions use the task`() {
        places.agent("9.9.4", "9.9.5")
        places.reported("9.9.6", isolated = true)
        val route = places.route()
        route.learn(build, places.out, TASK_ROUTE)

        assertThat(route.declined(build)).isEqualTo("Gradle 9.9.6 is not a version the agent knows")
    }

    @Test
    fun `uses the task if the agent is missing`() {
        places.reported("9.9.4", isolated = true)
        val route = places.route()
        route.learn(build, places.out, TASK_ROUTE)

        assertThat(route.declined(build)).isEqualTo("the installation has no ${places.agent}")
    }

    @Test
    fun `a properties change forces the task until the next sync report`() {
        val changed =
            listOf(
                build.resolve("gradle.properties"),
                places.userHome.resolve("gradle.properties"),
                build.resolve("gradle/wrapper/gradle-wrapper.properties")
            )

        changed.forEach { file ->
            val route = places.eligible()
            file.parent.createDirectories()
            file.writeText("org.gradle.unsafe.isolated-projects=false")

            assertThat(route.declined(build)).isEqualTo("a Gradle properties file changed since Isolated Projects was reported active")
            route.learn(build, places.out, TASK_ROUTE)
            assertThat(route.declined(build)).isNull()
            file.deleteExisting()
        }
    }

    @Test
    fun `uses the task after a Tooling API failure for that build`() {
        val route = places.eligible()

        route.failed(build, "Gradle said no")

        assertThat(route.declined(build))
            .isEqualTo("a sync through the Tooling API failed at $NOW (Gradle said no), so the task runs until the worker restarts")
        assertThat(route.declined(build.resolveSibling("another"))).startsWith("no sync of this build")
    }

    @Test
    fun `uses the task if the report omits the Gradle version`() {
        val route = places.eligible()
        places.out.resolve("%.json").writeText("""{"path":":"}""")

        route.learn(build, places.out, TASK_ROUTE)

        assertThat(route.declined(build)).startsWith("no sync of this build")
    }

    @Test
    fun `uses the task if the root project report is missing`() {
        val route = places.eligible()

        route.learn(build, places.base.resolve("nowhere"), TASK_ROUTE)

        assertThat(route.declined(build)).startsWith("no sync of this build")
    }

    @Test
    fun `the agent is active if it supports the newest daemon and skipped no classes`() {
        val route = places.route()
        places.record.writeText("5 inactive: Gradle 9.9.3 is not a version this agent knows\n7 active: Gradle 9.9.4\n7 changed a/B\n")

        assertThat(route.agentFailure()).isNull()
    }

    @Test
    fun `the agent is inactive with no record, a rejected daemon or a skipped class`() {
        val route = places.route()

        assertThat(route.agentFailure()).isEqualTo("the agent recorded nothing in ${places.record}")
        places.record.writeText("7 active: Gradle 9.9.4\n8 inactive: this JVM is not a Gradle daemon\n")
        assertThat(route.agentFailure()).isEqualTo("the agent recorded: inactive: this JVM is not a Gradle daemon")
        places.record.writeText("7 active: Gradle 9.9.4\n7 changed a/B\n7 unchanged a/C: its bytes are 1, not the known 2\n")
        assertThat(route.agentFailure()).isEqualTo("the agent recorded: unchanged a/C: its bytes are 1, not the known 2")
    }

    @Test
    fun `reports each synced build's last and next sync methods`() {
        val route = places.eligible()
        val other = build.resolveSibling("other")
        places.reported("9.9.4", isolated = false)
        route.learn(other, places.out, TOOLING_ROUTE)

        assertThat(route.describe())
            .containsExactly(
                "$build: last synced by the task at $NOW, next by the Tooling API",
                "$other: last synced by the Tooling API at $NOW, next by the task (Isolated Projects is not active in the build)",
            )
            .inOrder()
    }

    @Test
    fun `uses the environment's Gradle user home or defaults to the one under the user's home`() {
        assertThat(gradleUserHome(mapOf("GRADLE_USER_HOME" to "/elsewhere"))).isEqualTo(Path.of("/elsewhere"))
        assertThat(gradleUserHome(emptyMap())).isEqualTo(Path.of(System.getProperty("user.home"), ".gradle"))
    }
}
