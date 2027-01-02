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

import com.toasttab.entangler.SyncRoute
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

internal val NOW: Instant = Instant.parse("2026-01-02T03:04:05Z")

internal class Places(
    directory: Path
) {
    val base: Path = directory.createDirectories().toRealPath()
    val build: Path = base.resolve("checkout").createDirectories()
    val out: Path = base.resolve("out").createDirectories()
    val agent: Path = base.resolve("gradle-agent.jar")
    val userHome: Path = base.resolve("home").createDirectories()

    val kept: Path = base.resolve("facts")

    fun agent(vararg versions: String, revision: String = "1", serves: String? = null, jar: Path = agent) {
        JarOutputStream(Files.newOutputStream(jar)).use { held ->
            held.putNextEntry(JarEntry("com/toasttab/entangler/gradleagent/versions"))
            held.write(versions.joinToString("\n", postfix = "\n").toByteArray())
            held.putNextEntry(JarEntry("com/toasttab/entangler/gradleagent/revision"))
            held.write("$revision\n".toByteArray())
            if (serves != null) {
                held.putNextEntry(JarEntry("com/toasttab/entangler/gradleagent/serves"))
                held.write("$serves\n".toByteArray())
            }
        }
    }

    fun reported(version: String, isolated: Boolean, marker: String? = "1") {
        out.resolve("%.json").writeText(root(version, isolated))
        out.resolve(DAEMON_AGENT).writeText(marker.orEmpty())
    }

    fun route(setting: SyncRoute = SyncRoute.ON, dedicated: Boolean = false): Route =
        Route({
            setting
        }, dedicated, agent, kept, userHome, { files -> files.joinToString("|") { if (it.exists()) it.readText() else "" } }) { NOW }

    fun eligible(marker: String? = "1", setting: SyncRoute = SyncRoute.ON): Route {
        agent("9.9.4")
        reported("9.9.4", isolated = true, marker)
        return route(setting).also { it.learn(build, out, TASK_ROUTE, byTask = true) }
    }
}

internal fun root(version: String, isolated: Boolean): String =
    """{"path":":","gradle":{"version":"$version","isolated":$isolated}}"""
