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

package com.toasttab.entangler.gradleagent

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.instrument.ClassFileTransformer
import java.lang.instrument.Instrumentation
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path

private const val DAEMON = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"

private fun instrumentation(added: MutableList<ClassFileTransformer>, refusal: Throwable? = null): Instrumentation =
    Proxy.newProxyInstance(Instrumentation::class.java.classLoader, arrayOf(Instrumentation::class.java)) { _, _, arguments ->
        if (refusal != null) {
            throw refusal
        }
        added += arguments.first() as ClassFileTransformer
    } as Instrumentation

class AgentTest {
    @TempDir
    lateinit var directory: Path

    private val added = mutableListOf<ClassFileTransformer>()

    private val file: Path
        get() = directory.resolve("record")

    private fun installed(command: String?, refusal: Throwable? = null): List<String> {
        install(command, Record(file.toString(), 7), instrumentation(added, refusal))
        return Files.readAllLines(file)
    }

    @Test
    fun `installs the transformer on supported Gradle daemons`() {
        assertThat(installed("$DAEMON 9.9.4")).containsExactly("7 active: Gradle 9.9.4")
        assertThat(added.single()).isInstanceOf(GradleTransformer::class.java)
    }

    @Test
    fun `skips unsupported Gradle daemons and records why`() {
        assertThat(installed("$DAEMON 9.9.5")).containsExactly("7 inactive: Gradle 9.9.5 is not a version this agent knows")
        assertThat(added).isEmpty()
    }

    @Test
    fun `skips JVMs that are not Gradle daemons and records why`() {
        val commands = listOf(null, "", DAEMON, "org.gradle.wrapper.GradleWrapperMain 9.9.4", "$DAEMON 9.9.4 more")

        commands.forEach { assertThat(installed(it).last()).isEqualTo("7 inactive: this JVM is not a Gradle daemon") }
        assertThat(added).isEmpty()
    }

    @Test
    fun `logs why the JVM rejected the transformer and lets it start`() {
        assertThat(installed("$DAEMON 9.9.4", IllegalStateException("no"))).containsExactly("7 inactive: java.lang.IllegalStateException: no")
    }

    @Test
    fun `records that this JVM is not a Gradle daemon under its process id`() {
        Agent.premain(file.toString(), instrumentation(added))

        assertThat(Files.readAllLines(file)).containsExactly("${ProcessHandle.current().pid()} inactive: this JVM is not a Gradle daemon")
        assertThat(added).isEmpty()
    }

    @Test
    fun `installs even if the record file is missing or unwritable`() {
        Agent.premain(null, instrumentation(added))
        install("$DAEMON 9.9.4", Record("", 7), instrumentation(added))
        install("$DAEMON 9.9.4", Record(directory.toString(), 7), instrumentation(added))

        assertThat(added).hasSize(2)
        assertThat(Files.list(directory).use { it.count() }).isEqualTo(0)
    }
}
