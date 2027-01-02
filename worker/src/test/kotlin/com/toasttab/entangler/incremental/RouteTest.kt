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
import com.toasttab.entangler.SyncRoute
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

class RouteTest(
    @TempDir temporary: Path
) {
    private val places = Places(temporary)
    private val build = places.build

    @Test
    fun `uses the Tooling API when the build reports Isolated Projects on a supported Gradle version`() {
        assertThat(places.eligible().declined(build)).isNull()
    }

    @Test
    fun `uses the build's daemons when their agent revision matches this installation`() {
        assertThat(places.eligible(marker = "1").shared(build)).isTrue()
    }

    @Test
    fun `uses the build's daemons if the agent jar supports their older revision`() {
        places.agent("9.9.4", revision = "2", serves = "1")
        places.reported("9.9.4", isolated = true, marker = "1")
        val route = places.route().also { it.learn(build, places.out, TASK_ROUTE, byTask = true) }

        assertThat(route.accepted).containsExactly("2", "1").inOrder()
        assertThat(route.declined(build)).isNull()
        assertThat(route.shared(build)).isTrue()
        assertThat(route.marker(build)).isEqualTo("1")
        assertThat(places.route().marker(places.base.resolve("another"))).isNull()
    }

    @Test
    fun `reuses the last task report after restart until a relevant file changes`() {
        places.eligible()
        val later = places.route()
        val known = later.declined(build)
        val marker = later.marker(build)
        places.userHome.resolve("gradle.properties").writeText("org.gradle.unsafe.isolated-projects=false\n")

        assertThat(known).isNull()
        assertThat(marker).isEqualTo("1")
        assertThat(later.shared(build)).isTrue()
        assertThat(places.route().declined(build)).isEqualTo("a Gradle properties file changed since Isolated Projects was reported active")
        assertThat(places.route().declined(places.base.resolve("another"))).startsWith("no sync of this build has said")
    }

    @Test
    fun `forgets cached build data if a report omits Gradle and ignores unreadable cache entries`() {
        val route = places.eligible()
        places.kept.listDirectoryEntries().single().writeText("not what was kept")
        val unreadable = places.route().declined(build)
        route.learn(build, places.out, TASK_ROUTE, byTask = true)
        val again = places.route().declined(build)
        places.out.resolve("%.json").writeText("""{"path":":"}""")
        route.learn(build, places.out, TASK_ROUTE, byTask = true)

        assertThat(unreadable).startsWith("no sync of this build has said")
        assertThat(again).isNull()
        assertThat(places.kept.listDirectoryEntries()).isEmpty()
        assertThat(places.route().declined(build)).startsWith("no sync of this build has said")
    }

    @Test
    fun `skips the build's own daemons in per-checkout mode`() {
        places.eligible()
        val route = places.route(dedicated = true).also { it.learn(build, places.out, TASK_ROUTE, byTask = true) }

        assertThat(route.declined(build)).isNull()
        assertThat(route.shared(build)).isFalse()
        assertThat(route.describe().last()).endsWith("next by the Tooling API on a Gradle daemon kept for this checkout's syncs")
    }

    @Test
    fun `uses a dedicated daemon if the build's daemons lack the agent`() {
        val without = places.eligible(marker = null)

        assertThat(without.declined(build)).isNull()
        assertThat(without.shared(build)).isFalse()
        assertThat(places.route().shared(build)).isFalse()
    }

    @Test
    fun `uses the task for a different agent revision until a task sync reports the current one`() {
        val route = places.eligible(marker = "0")

        assertThat(route.declined(build))
            .isEqualTo(
                "the build's Gradle daemons load revision 0 of the agent and this worker ships revision 1, " +
                    "so the task runs until a daemon started since answers it"
            )
        assertThat(route.shared(build)).isFalse()

        places.reported("9.9.4", isolated = true, marker = "1")
        route.learn(build, places.out, TASK_ROUTE, byTask = true)
        assertThat(route.declined(build)).isNull()
        assertThat(route.shared(build)).isTrue()
    }

    @Test
    fun `a Tooling API sync cannot establish the build's daemon marker`() {
        val route = places.eligible(marker = null)
        places.reported("9.9.4", isolated = true, marker = "1")

        route.learn(build, places.out, TOOLING_ROUTE, byTask = false)

        assertThat(route.shared(build)).isFalse()
    }

    @Test
    fun `uses the task if the last task sync omitted the daemon marker`() {
        val route = places.eligible()
        places.out.resolve(DAEMON_AGENT).deleteExisting()

        route.learn(build, places.out, TASK_ROUTE, byTask = true)

        assertThat(route.declined(build)).startsWith("no sync of this build")
    }

    @Test
    fun `leaving the setting off forces the task regardless of the report`() {
        places.eligible()
        val off = places.route(SyncRoute.OFF)
        off.learn(build, places.out, TASK_ROUTE, byTask = true)

        assertThat(off.declined(build)).isEqualTo("the route is off")
        assertThat(off.drawing).isFalse()
        assertThat(places.route(SyncRoute.HALF).drawing).isTrue()
    }

    @Test
    fun `this worker's first sync of a build runs the task`() {
        places.agent("9.9.4")

        assertThat(places.route().declined(build)).isEqualTo("no sync of this build has said whether Isolated Projects is active")
    }

    @Test
    fun `builds without Isolated Projects run the task`() {
        places.agent("9.9.4")
        places.reported("9.9.4", isolated = false)
        val route = places.route()
        route.learn(build, places.out, TASK_ROUTE, byTask = true)

        assertThat(route.declined(build)).isEqualTo("Isolated Projects is not active in the build")
    }

    @Test
    fun `unsupported Gradle versions use the task`() {
        places.agent("9.9.4", "9.9.5")
        places.reported("9.9.6", isolated = true)
        val route = places.route()
        route.learn(build, places.out, TASK_ROUTE, byTask = true)

        assertThat(route.declined(build)).isEqualTo("Gradle 9.9.6 is not a version the agent knows")
    }

    @Test
    fun `runs the task if the worker lacks the agent jar`() {
        places.reported("9.9.4", isolated = true)
        val route = places.route()
        route.learn(build, places.out, TASK_ROUTE, byTask = true)

        assertThat(route.declined(build)).isEqualTo("there is no ${places.agent}")
    }

    @Test
    fun `a properties change forces the task until the next sync report`() {
        val changed =
            listOf(
                build.resolve("gradle.properties"),
                places.userHome.resolve("gradle.properties"),
                build.resolve("gradle/wrapper/gradle-wrapper.properties"),
            )

        changed.forEach { file ->
            val route = places.eligible()
            file.parent.createDirectories()
            file.writeText("org.gradle.unsafe.isolated-projects=false")

            assertThat(route.declined(build)).isEqualTo("a Gradle properties file changed since Isolated Projects was reported active")
            route.learn(build, places.out, TASK_ROUTE, byTask = true)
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
    fun `uses the task if the report is missing or omits Gradle`() {
        val route = places.eligible()
        places.out.resolve("%.json").writeText("""{"path":":"}""")

        route.learn(build, places.out, TASK_ROUTE, byTask = true)
        assertThat(route.declined(build)).startsWith("no sync of this build")

        places.eligible().also { it.learn(build, places.base.resolve("nowhere"), TASK_ROUTE, byTask = true) }.let {
            assertThat(it.declined(build)).startsWith("no sync of this build")
        }
    }

    @Test
    fun `shows each build's last sync route, next route and daemon`() {
        val route = places.eligible(marker = "1")
        val own = build.resolveSibling("own")
        val other = build.resolveSibling("other")
        places.reported("9.9.4", isolated = true, marker = null)
        route.learn(own, places.out, TASK_ROUTE, byTask = true)
        places.reported("9.9.4", isolated = false)
        route.learn(other, places.out, TOOLING_ROUTE, byTask = true)
        val argument = "-javaagent:${places.agent}"

        assertThat(route.describe())
            .containsExactly(
                "the agent: add $argument to org.gradle.jvmargs in ${places.userHome}/gradle.properties for a build's own Gradle daemons to load it",
                "sync of $build: last synced by the task at $NOW, next by the Tooling API on the build's Gradle daemons",
                "sync of $other: last synced by the Tooling API at $NOW, next by the task (Isolated Projects is not active in the build)",
                "sync of $own: last synced by the task at $NOW, next by the Tooling API on its own Gradle daemon, beside the build's: " +
                    "add $argument to org.gradle.jvmargs to share them",
            )
            .inOrder()
    }

    @Test
    fun `quotes the agent argument when its directory contains a space`() {
        val spaced = places.base.resolve("Application Support").createDirectories().resolve("gradle-agent.jar")
        val route = Route({ SyncRoute.ON }, false, spaced, places.kept, places.userHome, { "" }) { NOW }

        assertThat(route.argument).isEqualTo("\"-javaagent:$spaced\"")
        assertThat(places.route().argument).isEqualTo("-javaagent:${places.agent}")
    }

    @Test
    fun `an unreadable agent jar yields no versions or revision and the task runs`() {
        places.reported("9.9.4", isolated = true)
        places.agent.writeText("not a jar")
        val route = places.route()
        route.learn(build, places.out, TASK_ROUTE, byTask = true)

        assertThat(route.revision).isEmpty()
        assertThat(route.declined(build)).isEqualTo("Gradle 9.9.4 is not a version the agent knows")
    }

    @Test
    fun `reads the agent revision from its jar`() {
        places.agent("9.9.4", revision = "12")

        assertThat(places.route().revision).isEqualTo("12")
    }

    @Test
    fun `installs the agent jar for daemons only if it's missing or different`() {
        val shipped = places.base.resolve("shipped.jar")
        val stable = places.base.resolve("kept/in place/gradle-agent.jar")
        places.agent("9.9.4", jar = shipped)

        assertThat(installAgent(shipped, stable)).isNull()
        val first = stable.getLastModifiedTime()
        assertThat(Files.mismatch(shipped, stable)).isEqualTo(-1L)
        assertThat(installAgent(shipped, stable)).isNull()
        assertThat(stable.getLastModifiedTime()).isEqualTo(first)

        places.agent("9.9.4", "9.9.5", jar = shipped)
        assertThat(installAgent(shipped, stable)).isNull()
        assertThat(Files.mismatch(shipped, stable)).isEqualTo(-1L)
        assertThat(Files.list(stable.parent).use { it.count() }).isEqualTo(1)
    }

    @Test
    fun `leaves the installed jar alone if the source jar is missing or the destination is unwritable`() {
        val shipped = places.base.resolve("shipped.jar")
        val stable = places.base.resolve("kept/gradle-agent.jar")

        assertThat(installAgent(shipped, stable)).isNull()
        assertThat(Files.exists(stable)).isFalse()

        places.agent("9.9.4", jar = shipped)
        places.base.resolve("kept").writeText("a file where the directory would be")
        assertThat(installAgent(shipped, stable)).startsWith("the agent's jar could not be put at $stable: ")
        assertThat(places.base.resolve("kept").readText()).isEqualTo("a file where the directory would be")
    }

    @Test
    fun `uses the environment's Gradle user home or defaults to the one under the user's home`() {
        assertThat(gradleUserHome(mapOf("GRADLE_USER_HOME" to "/elsewhere"))).isEqualTo(Path.of("/elsewhere"))
        assertThat(gradleUserHome(emptyMap())).isEqualTo(Path.of(System.getProperty("user.home"), ".gradle"))
    }
}
