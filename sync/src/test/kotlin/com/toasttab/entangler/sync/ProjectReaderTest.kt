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

import com.android.build.gradle.internal.dependency.IdentityTransform
import com.android.build.gradle.internal.dependency.StampTransform
import com.google.common.truth.Truth.assertThat
import com.google.devtools.ksp.gradle.KspAATask
import org.gradle.api.attributes.Attribute
import org.gradle.jvm.tasks.Jar
import org.gradle.util.GradleVersion
import org.jetbrains.kotlin.gradle.internal.KaptWithoutKotlincTask
import org.jetbrains.kotlin.gradle.tasks.FriendlessCompile
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import kotlin.io.path.createDirectories

class ProjectReaderTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary.resolve("checkout").createDirectories())
    private val project = checkout.project

    @Test
    fun `reports only project metadata when no analysis is configured`() {
        assertThat(checkout.reported()).containsExactly(
            "path", ":",
            "dir", "",
            "script", null,
            "read", null,
            "sets", emptyList<String>(),
            "included", emptyList<String>(),
            "compile", null,
            "sections", emptyMap<String, Any>(),
            "offers", emptyList<Any>(),
            "fixtures", emptyList<Any>(),
            "classes", emptyList<String>(),
            "tasks", emptyMap<String, Any>(),
            "umbrellas", emptyList<String>(),
            "compiles", emptyList<String>(),
            "friends", emptyMap<String, Any>(),
            "sources", emptyMap<String, Any>(),
            "classpaths", emptyMap<String, Any>(),
            "unread", emptyMap<String, Any>(),
            "awaited", emptyMap<String, Any>(),
            "unvisited", null,
            "outputs", emptyMap<String, Any>(),
            "generates", emptyList<String>(),
            "builders", emptyMap<String, String>(),
            "gradle", mapOf("version" to GradleVersion.current().version, "isolated" to false)
        )
        assertThat(checkout.reader().read().shared).isEmpty()
    }

    @Test
    fun `reads project tasks by name regardless of registration order`() {
        listOf("zeta", "alpha", "midway").forEach { project.tasks.register(it) }

        val read = checkout.reader().types.keys.filter { it in setOf("zeta", "alpha", "midway") }

        assertThat(read).containsExactly("alpha", "midway", "zeta").inOrder()
        assertThat(checkout.reader().types.keys).isInOrder()
    }

    @Test
    fun `reports the hash of the build script as read`() {
        checkout.file("build.gradle", "// a script")

        assertThat(checkout.reported()["read"]).isEqualTo(sha256("// a script".toByteArray()))
    }

    @Test
    fun `only the root project reports the Gradle version in use`() {
        assertThat(checkout.reported(checkout.child("other"))["gradle"]).isNull()
    }

    @Test
    fun `reports Isolated Projects as disabled if Gradle lacks the feature type`() {
        assertThat(checkout.reader().isolated("org.gradle.api.configuration.NoSuchFeatures")).isFalse()
    }

    @Test
    fun `reports the names of the project's source set compile tasks`() {
        listOf("compileTestKotlin", "compileJava", "compileDebugUnitTestJavaWithJavac", "compileOnly", "kotlinCompile").forEach {
            project.tasks.register(it)
        }

        assertThat(checkout.reported()["compiles"]).isEqualTo(listOf("compileDebugUnitTestJavaWithJavac", "compileJava", "compileTestKotlin"))
    }

    @Test
    fun `reports friend paths for each Kotlin compile task`() {
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java)
        project.tasks.register("compileDebugUnitTestKotlin", KotlinCompile::class.java) {
            it.friendPaths.from(project.layout.buildDirectory.file("jars/debug/classes.jar"), "/elsewhere/fixtures.jar")
        }
        project.tasks.register("compileDebugJavaWithJavac")
        project.tasks.register("compileOldKotlin", FriendlessCompile::class.java)

        assertThat(checkout.reported()["friends"]).isEqualTo(
            mapOf(
                "compileDebugKotlin" to emptyList<String>(),
                "compileDebugUnitTestKotlin" to listOf("build/jars/debug/classes.jar", "/elsewhere/fixtures.jar")
            )
        )
    }

    @Test
    fun `reports Kotlin compile classpaths in task order and each compile task's output directory`() {
        project.gradle.startParameter.isOffline = true
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java) {
            it.libraries.from("/sdk/android.jar", project.layout.buildDirectory.file("jars/debug/R.jar"), "/elsewhere/library.jar")
            it.destinationDirectory.set(project.layout.buildDirectory.dir("classes/debug"))
        }
        project.tasks.register("compileDebugJavaWithJavac")
        project.tasks.register("compileOldKotlin", FriendlessCompile::class.java)

        val reported = checkout.reported()

        assertThat(reported["classpaths"]).isEqualTo(
            mapOf("compileDebugKotlin" to listOf("/sdk/android.jar", "build/jars/debug/R.jar", "/elsewhere/library.jar"))
        )
        assertThat((reported["unread"] as Map<*, *>).keys).containsExactly("compileOldKotlin")
        assertThat(reported["outputs"]).isEqualTo(mapOf("compileDebugKotlin" to "build/classes/debug"))
    }

    @Test
    fun `records Gradle's classpath error for the failed task and reads the others`() {
        project.gradle.startParameter.isOffline = true
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java) { it.libraries.from("/sdk/android.jar") }
        project.tasks.register("compileReleaseKotlin", KotlinCompile::class.java) {
            it.libraries.from(
                Callable<Any> {
                    throw IllegalStateException(
                        "Could not resolve all files for configuration ':releaseCompileClasspath'.",
                        IllegalStateException("No cached version of com.example:missing:1.0 available for offline mode.")
                    )
                }
            )
        }

        val reported = checkout.reported()

        assertThat(reported["classpaths"]).isEqualTo(mapOf("compileDebugKotlin" to listOf("/sdk/android.jar")))
        assertThat(reported["unread"])
            .isEqualTo(
                mapOf(
                    "compileReleaseKotlin" to
                        "Could not resolve all files for configuration ':releaseCompileClasspath'. " +
                        "No cached version of com.example:missing:1.0 available for offline mode."
                )
            )
    }

    @Test
    fun `marks the task unread and names the missing file when Gradle cannot determine its transform output`() {
        project.gradle.startParameter.isOffline = true
        val beside = checkout.child("beside").also { it.pluginManager.apply("java-library") }
        val type = Attribute.of("artifactType", String::class.java)
        project.dependencies.registerTransform(StampTransform::class.java) {
            it.from.attribute(type, "jar")
            it.to.attribute(type, "stamped")
        }
        val classpath = project.configurations.create("debugCompileClasspath")
        project.dependencies.add(classpath.name, beside)
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java) {
            it.libraries.from(classpath.incoming.artifactView { view -> view.attributes.attribute(type, "stamped") }.files)
        }

        val reported = checkout.reported()

        assertThat(reported["classpaths"]).isEqualTo(emptyMap<String, Any>())
        assertThat(reported["unread"])
            .isEqualTo(
                mapOf(
                    "compileDebugKotlin" to
                        "${checkout.root}/beside/build/libs/beside.jar is not written, and what Gradle transforms it to is not known until it is"
                )
            )
        assertThat(reported["awaited"]).isEqualTo(mapOf("compileDebugKotlin" to "beside/build/libs/beside.jar"))
    }

    @Test
    fun `falls back to Gradle resolution for every task on an incompatible Gradle version`() {
        project.gradle.startParameter.isOffline = true
        val beside = checkout.child("beside").also { it.pluginManager.apply("java-library") }
        val type = Attribute.of("artifactType", String::class.java)
        project.dependencies.registerTransform(IdentityTransform::class.java) {
            it.from.attribute(type, "jar")
            it.to.attribute(type, "android-classes-jar")
        }
        val classpath = project.configurations.create("debugCompileClasspath")
        project.dependencies.add(classpath.name, beside)
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java) {
            it.libraries.from(classpath.incoming.artifactView { view -> view.attributes.attribute(type, "android-classes-jar") }.files)
        }
        project.tasks.register("compileKotlin", KotlinCompile::class.java) { it.libraries.from("/sdk/android.jar") }
        val reader = checkout.reader()
        reader.members = renamed(4, "gone")

        val unwritten = parsed(reader.read().project)
        checkout.file("beside/build/libs/beside.jar")
        val written = parsed(reader.read().project)

        assertThat(unwritten["classpaths"]).isEqualTo(mapOf("compileKotlin" to listOf("/sdk/android.jar")))
        assertThat((unwritten["unread"] as Map<*, *>).keys).containsExactly("compileDebugKotlin")
        assertThat(unwritten["unread"].toString()).contains("File/directory does not exist")
        assertThat(unwritten["unvisited"])
            .isEqualTo("org.gradle.api.internal.artifacts.transform.TransformStepNode\$InitialTransformStepNode has no gone")
        assertThat(written["unvisited"]).isEqualTo(unwritten["unvisited"])
    }

    @Test
    fun `falls back to Gradle resolution when inspecting a task's libraries fails`() {
        project.gradle.startParameter.isOffline = true
        project.tasks.register("compileKotlin", KotlinCompile::class.java) { it.libraries.from("/sdk/android.jar") }
        val reader = checkout.reader()
        reader.members = renamed(0, "getFrom")

        val reported = parsed(reader.read().project)

        assertThat(reported["classpaths"]).isEqualTo(mapOf("compileKotlin" to listOf("/sdk/android.jar")))
        assertThat(reported["unread"]).isEqualTo(emptyMap<String, Any>())
        assertThat(reported["unvisited"]).isNotNull()
    }

    @Test
    fun `online sync skips all compile classpaths and records why for each task`() {
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java) { it.libraries.from("/sdk/android.jar") }
        project.tasks.register("compileReleaseKotlin", KotlinCompile::class.java) { it.libraries.from(Callable<Any> { error("fetched") }) }

        val reported = checkout.reported()

        assertThat(reported["classpaths"]).isEqualTo(emptyMap<String, List<String>>())
        assertThat(reported["unread"])
            .isEqualTo(mapOf("compileDebugKotlin" to "the sync ran online", "compileReleaseKotlin" to "the sync ran online"))
    }

    @Test
    fun `reports source directories for each Kotlin compile task using the root directory for a file tree`() {
        checkout.file("src/suite/sources/A.kt")
        checkout.file("loose/B.kt")
        project.tasks.register("compileDebugKotlin", KotlinCompile::class.java)
        project.tasks.register("compileSuiteKotlin", KotlinCompile::class.java) {
            it.source(
                arrayOf(
                    Callable {
                        project.fileTree("src/suite/sources")
                    }
                ),
                project.layout.buildDirectory.dir("generated/suite"),
                "loose/B.kt"
            )
            it.source(Callable<Any> { error("not set up") })
        }
        project.tasks.register("compileOldKotlin", FriendlessCompile::class.java)

        assertThat(checkout.reported()["sources"]).isEqualTo(
            mapOf(
                "compileDebugKotlin" to emptyList<String>(),
                "compileSuiteKotlin" to listOf("src/suite/sources", "build/generated/suite", "loose/B.kt")
            )
        )
    }

    @Test
    fun `identifies annotation processing tasks that generate sources by task type`() {
        project.tasks.register("kspTestKotlin", KspAATask::class.java)
        project.tasks.register("kaptKotlin", KaptWithoutKotlincTask::class.java)
        project.tasks.register("generateProto", KspAATask::class.java)
        project.tasks.register("kspKotlin")

        assertThat(checkout.reported()["generates"]).isEqualTo(listOf("generateProto", "kaptKotlin", "kspTestKotlin"))
    }

    @Test
    fun `reports the project's source sets`() {
        checkout.file("src/main/kotlin/A.kt")
        checkout.file("src/androidTest/kotlin/OnDevice.kt")

        assertThat(checkout.reported()["sets"]).isEqualTo(listOf("androidTest", "main"))
    }

    @Test
    fun `reports the checkout-relative project directory and build script if present`() {
        val other = checkout.child("other")
        checkout.file("other/build.gradle")

        val reported = checkout.reported(other)

        assertThat(reported["path"]).isEqualTo(":other")
        assertThat(reported["dir"]).isEqualTo("other")
        assertThat(reported["script"]).isEqualTo("other/build.gradle")
    }

    @Test
    fun `returns checkout-relative paths for both symlinks and real checkout paths`() {
        val linked = File(checkout.root.parentFile, "${checkout.root.name}-link")
        Files.createSymbolicLink(linked.toPath(), checkout.root.toPath())
        val reader = ProjectReader(project, linked.path)

        assertThat(reader.rel(File(linked, "src/A.kt"))).isEqualTo("src/A.kt")
        assertThat(reader.rel(File(checkout.root, "src/A.kt"))).isEqualTo("src/A.kt")
        assertThat(reader.rel(checkout.root)).isEmpty()
        assertThat(reader.rel(File(checkout.root.path + "-sibling", "A.kt"))).isEqualTo("${checkout.root}-sibling/A.kt")
    }

    @Test
    fun `reports the jar and main classes for a JVM project`() {
        project.pluginManager.apply("java-library")

        val reported = checkout.reported()

        assertThat(reported["offers"]).isEqualTo(listOf(listOf("build/libs/fixture.jar")))
        assertThat(reported["builders"]).isEqualTo(mapOf("build/libs/fixture.jar" to ":jar"))
        assertThat(reported["classes"]).isEqualTo(listOf("build/classes/java/main"))
    }

    @Test
    fun `reports separate jars for test fixtures and main classes`() {
        project.pluginManager.apply("java-library")
        project.pluginManager.apply("java-test-fixtures")

        val reported = checkout.reported()

        assertThat(reported["fixtures"]).isEqualTo(listOf(listOf("build/libs/fixture-test-fixtures.jar")))
        assertThat(reported["offers"]).isEqualTo(listOf(listOf("build/libs/fixture.jar")))
    }

    @Test
    fun `identifies the tasks that build the project's jar and its test fixtures jar`() {
        project.pluginManager.apply("java-library")
        project.pluginManager.apply("java-test-fixtures")

        assertThat(checkout.reported()["builders"])
            .isEqualTo(mapOf("build/libs/fixture-test-fixtures.jar" to ":testFixturesJar", "build/libs/fixture.jar" to ":jar"))
    }

    @Test
    fun `lists only the task that builds the jar the project offers`() {
        project.pluginManager.apply("java-library")
        project.tasks.register("sourcesJar", Jar::class.java) { it.archiveClassifier.set("sources") }
        project.tasks.register("brokenJar", Jar::class.java) { it.destinationDirectory.set(project.provider { error("no directory") }) }

        assertThat(checkout.reported()["builders"]).isEqualTo(mapOf("build/libs/fixture.jar" to ":jar"))
    }

    @Test
    fun `reports no classes when sourceSets has the wrong type`() {
        project.extensions.add("sourceSets", "not source sets")

        assertThat(checkout.reported()["classes"]).isEqualTo(emptyList<String>())
    }

    @Test
    fun `lists declared dependencies without resolving the configuration`() {
        val declared = project.configurations.create("declared")
        project.dependencies.add("declared", project.files("libs/local.jar"))
        project.dependencies.add("declared", checkout.child("beside"))
        project.dependencies.add("declared", "lib:added:1")

        assertThat(checkout.reader().declared(declared)).containsExactly("libs/local.jar", "project::beside", "lib:added:1")
        assertThat(checkout.reader().declared(null)).isEmpty()
    }

    @Test
    fun `reports the first error line but rethrows failures caused by Gradle being offline`() {
        val failure = IllegalStateException("could not resolve\nfor these reasons")
        val uncached = IllegalStateException("No cached version of lib:rules:1 available for offline mode.")
        val unfetched = IllegalStateException("could not resolve", IllegalStateException("could not resolve lib:rules:1", uncached))
        val several = Several(listOf(failure, unfetched))

        assertThat(checkout.reader().unable(failure)).isEqualTo("java.lang.IllegalStateException: could not resolve")
        assertThat(checkout.reader().unable(unfetched)).isEqualTo("java.lang.IllegalStateException: could not resolve")
        project.gradle.startParameter.isOffline = true
        assertThat(checkout.reader().unable(failure)).isEqualTo("java.lang.IllegalStateException: could not resolve")
        assertThat(runCatching { checkout.reader().unable(unfetched) }.exceptionOrNull()).isSameInstanceAs(unfetched)
        assertThat(runCatching { checkout.reader().unable(several) }.exceptionOrNull()).isSameInstanceAs(several)
    }

    @Test
    fun `reports a self-caused exception without looping`() {
        val failure = Circular()
        project.gradle.startParameter.isOffline = true

        assertThat(checkout.reader().unable(failure)).endsWith("Circular: went round")
    }

    @Test
    fun `names bytes by their SHA-256 hash`() {
        assertThat(sha256(ByteArray(0))).isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
    }
}

private class Several(
    val causes: List<Throwable>
) : Exception("could not resolve all files")

private class Circular : Exception("went round") {
    override val cause: Throwable = this
}
