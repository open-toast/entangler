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
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.lang.instrument.ClassFileTransformer
import java.lang.instrument.Instrumentation
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

private const val DAEMON = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"

private fun instrumentation(added: MutableList<ClassFileTransformer>, refusal: Throwable? = null): Instrumentation =
    Proxy.newProxyInstance(Instrumentation::class.java.classLoader, arrayOf(Instrumentation::class.java)) { _, _, arguments ->
        if (refusal != null) {
            throw refusal
        }
        added += arguments.first() as ClassFileTransformer
    } as Instrumentation

private fun daemon(version: String = gradleVersion, home: Path = gradleHome): Started =
    Started("$DAEMON $version", "$home/lib/gradle-daemon-main-$version.jar")

private fun printed(block: () -> Unit): String {
    val out = System.out
    val err = System.err
    val caught = ByteArrayOutputStream()
    System.setOut(PrintStream(caught, true))
    System.setErr(PrintStream(caught, true))
    try {
        block()
    } finally {
        System.setOut(out)
        System.setErr(err)
    }
    return caught.toString()
}

class AgentTest {
    @TempDir
    lateinit var directory: Path

    private val added = mutableListOf<ClassFileTransformer>()
    private val marked = mutableMapOf<String, String>()

    private val file: Path
        get() = directory.resolve("record")

    private fun installed(started: Started, refusal: Throwable? = null, known: Map<String?, Map<String, Patch>> = knownGradle): List<String> {
        val said = printed { install(started, known, Record(file.toString(), 7), instrumentation(added, refusal), marked::put) }
        assertThat(said).isEmpty()
        return Files.readAllLines(file)
    }

    private fun distribution(bytes: (String) -> ByteArray?): Path {
        val plugins = Files.createDirectories(directory.resolve("gradle/lib/plugins"))
        knownGradle.getValue(gradleVersion).entries.groupBy { it.value.module }.forEach { (module, patches) ->
            JarOutputStream(Files.newOutputStream(plugins.resolve("$module-$gradleVersion.jar"))).use { jar ->
                patches.forEach { (name, _) ->
                    bytes(name)?.let {
                        jar.putNextEntry(JarEntry("$name.class"))
                        jar.write(it)
                    }
                }
            }
        }
        return directory.resolve("gradle")
    }

    @Test
    fun `installs the transformer and marks a supported daemon when its distribution has the expected classes`() {
        assertThat(installed(daemon())).containsExactly("7 active: Gradle $gradleVersion")
        assertThat(added.single()).isInstanceOf(GradleTransformer::class.java)
        assertThat(marked).containsExactly(MARKER, REVISION)
    }

    @Test
    fun `skips unsupported Gradle daemons without marking them and records why`() {
        assertThat(installed(daemon("9.9.5"))).containsExactly("7 inactive: Gradle 9.9.5 is not a version this agent knows")
        assertThat(added).isEmpty()
        assertThat(marked).isEmpty()
    }

    @Test
    fun `skips JVMs that are not Gradle daemons without marking them and records why`() {
        val commands = listOf(null, "", DAEMON, "org.gradle.wrapper.GradleWrapperMain 9.9.4", "$DAEMON 9.9.4 more")

        commands.forEach { assertThat(installed(Started(it, null)).last()).isEqualTo("7 inactive: this JVM is not a Gradle daemon") }
        assertThat(added).isEmpty()
        assertThat(marked).isEmpty()
    }

    @Test
    fun `skips installation and marking if the classpath lists no distribution`() {
        listOf(null, "", "elsewhere/other.jar").forEach { classPath ->
            assertThat(installed(Started("$DAEMON $gradleVersion", classPath)).last())
                .isEqualTo("7 inactive: the daemon's class path names no Gradle distribution")
        }
        assertThat(added).isEmpty()
        assertThat(marked).isEmpty()
    }

    @Test
    fun `skips installation and marking if a target class has unexpected bytes`() {
        val other = stock.shipped("org/gradle/api/Action")
        val home = distribution { name -> if (name == COMPONENT_PROVIDER) other else stock.shipped(name) }

        val recorded = installed(daemon(home = home))

        val known = knownGradle.getValue(gradleVersion).getValue(COMPONENT_PROVIDER).sha256
        assertThat(recorded).containsExactly("7 inactive: the bytes of $COMPONENT_PROVIDER are ${sha256(other)}, not the known $known")
        assertThat(added).isEmpty()
        assertThat(marked).isEmpty()
    }

    @Test
    fun `skips installation and marking if a target class or its jar is missing`() {
        val home = distribution { name -> if (name == SCHEMA_CODEC) null else stock.shipped(name) }
        val jar = home.resolve("lib/plugins/gradle-dependency-management-serialization-codecs-$gradleVersion.jar")

        assertThat(installed(daemon(home = home)).last()).isEqualTo("7 inactive: $jar holds no $SCHEMA_CODEC")
        Files.delete(jar)
        assertThat(installed(daemon(home = home)).last()).startsWith("7 inactive: java.nio.file.NoSuchFileException")
        assertThat(added).isEmpty()
        assertThat(marked).isEmpty()
    }

    @Test
    fun `skips installation and marking if a class does not match the rewrite`() {
        val home = distribution { name -> stock.shipped(name) }
        val misplaced = Patch("gradle-composite-builds", sha256(stock.shipped(COMPONENT_PROVIDER)), ::SchemaCodecRewrite)

        val recorded = installed(daemon(home = home), known = mapOf(gradleVersion to mapOf(COMPONENT_PROVIDER to misplaced)))

        assertThat(recorded).containsExactly("7 inactive: java.lang.IllegalStateException: writeStrategy takes rules from 0 places, not 2")
        assertThat(added).isEmpty()
        assertThat(marked).isEmpty()
    }

    @Test
    fun `records transformer rejection and lets the JVM start unmarked`() {
        assertThat(installed(daemon(), IllegalStateException("no"))).containsExactly("7 inactive: java.lang.IllegalStateException: no")
        assertThat(marked).isEmpty()
    }

    @Test
    fun `records this non-daemon JVM's process id without printing, installing a transformer or setting a marker`() {
        val said = printed { Agent.premain(file.toString(), instrumentation(added)) }

        assertThat(Files.readAllLines(file)).containsExactly("${ProcessHandle.current().pid()} inactive: this JVM is not a Gradle daemon")
        assertThat(said).isEmpty()
        assertThat(added).isEmpty()
        assertThat(System.getProperty(MARKER)).isNull()
    }

    @Test
    fun `installs silently even if the record file is missing or unwritable`() {
        val said =
            printed {
                Agent.premain(null, instrumentation(added))
                install(daemon(), knownGradle, Record("", 7), instrumentation(added), marked::put)
                install(daemon(), knownGradle, Record(directory.toString(), 7), instrumentation(added), marked::put)
            }

        assertThat(said).isEmpty()
        assertThat(added).hasSize(2)
        assertThat(Files.list(directory).use { it.count() }).isEqualTo(0)
    }

    @Test
    fun `starts a new record when the old one fills up`() {
        val record = Record(file.toString(), 7)
        Files.writeString(file, "x".repeat(RECORD_LIMIT.toInt() + 1))

        record.note("first")
        record.note("second")

        assertThat(Files.readAllLines(file)).containsExactly("7 first", "7 second").inOrder()
    }
}
