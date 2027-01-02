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

import com.android.build.gradle.internal.dependency.BrokenTransform
import com.android.build.gradle.internal.dependency.IdentityTransform
import com.android.build.gradle.internal.dependency.StampTransform
import com.google.common.truth.Truth.assertThat
import org.gradle.api.artifacts.transform.TransformAction
import org.gradle.api.artifacts.transform.TransformParameters
import org.gradle.api.attributes.Attribute
import org.gradle.api.file.FileCollection
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path

private val TYPE = Attribute.of("artifactType", String::class.java)
private const val CLASSES = "android-classes-jar"

class LibrariesTest(
    @TempDir temporary: Path
) {
    private val checkout = Checkout(temporary)
    private val project = checkout.project
    private val beside = checkout.child("beside").also { it.pluginManager.apply("java-library") }
    private val jar = File(checkout.root, "beside/build/libs/beside.jar")

    private fun transformed(transform: Class<out TransformAction<TransformParameters.None>>) {
        project.dependencies.registerTransform(transform) {
            it.from.attribute(TYPE, "jar")
            it.to.attribute(TYPE, CLASSES)
        }
    }

    private fun read(libraries: FileCollection): List<File> =
        files(libraries, GRADLE)

    private fun step(transform: Class<out TransformAction<*>>, from: String, to: String) {
        @Suppress("UNCHECKED_CAST")
        project.dependencies.registerTransform(transform as Class<TransformAction<TransformParameters.None>>) {
            it.from.attribute(TYPE, from)
            it.to.attribute(TYPE, to)
        }
    }

    private fun handed(absent: Boolean) {
        project.dependencies.registerTransform(IdentityTransform::class.java) {
            it.from.attribute(TYPE, "jar")
            it.to.attribute(TYPE, CLASSES)
            it.parameters.acceptNonExistentInputFile.set(absent)
        }
    }

    private fun classpath(vararg dependencies: Any): FileCollection {
        val classpath = project.configurations.create("debugCompileClasspath")
        dependencies.forEach { project.dependencies.add(classpath.name, it) }
        return classpath.incoming.artifactView { it.attributes.attribute(TYPE, CLASSES) }.files
    }

    private fun library(name: String): FileCollection =
        project.files(checkout.file("libs/$name", name))

    @Test
    fun `keeps an unbuilt project jar in Gradle's classpath order`() {
        handed(false)
        val after = checkout.child("after").also { it.pluginManager.apply("java-library") }
        val written = checkout.file("after/build/libs/after.jar")

        val read = read(project.files("/sdk/android.jar", classpath(library("first.jar"), beside, after)))

        assertThat(read).containsExactly(File("/sdk/android.jar"), File(checkout.root, "libs/first.jar"), jar, written).inOrder()
    }

    @Test
    fun `uses the unbuilt project classes path in place of Gradle's empty directory`() {
        handed(true)

        val given = classpath(beside)

        assertThat(given.files.map { it.name }).containsExactly("empty")
        assertThat(read(given)).containsExactly(jar)
    }

    @Test
    fun `uses Gradle's transform result for an existing jar`() {
        transformed(StampTransform::class.java)
        jar.parentFile.mkdirs()
        jar.writeText("classes")

        val given = classpath(library("first.jar"), beside)

        assertThat(read(given).map { it.name }).containsExactly("stamped-first.jar", "stamped-beside.jar").inOrder()
        assertThat(read(given)).isEqualTo(given.files.toList())
    }

    @Test
    fun `fails if Gradle would transform a missing jar into a different file`() {
        transformed(StampTransform::class.java)

        val failure = runCatching { read(classpath(beside)) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(Unwritten::class.java)
        assertThat(failure).hasMessageThat().isEqualTo("$jar is not written, and what Gradle transforms it to is not known until it is")
    }

    @Test
    fun `propagates Gradle transform failures unrelated to missing files`() {
        transformed(BrokenTransform::class.java)
        jar.parentFile.mkdirs()
        jar.writeText("classes")

        val failure = runCatching { read(classpath(beside)) }.exceptionOrNull()

        assertThat(failure).hasMessageThat().startsWith("Failed to transform beside.jar (project ':beside') to match attributes")
    }

    @Test
    fun `a missing project jar does not hide an unresolved dependency`() {
        handed(false)

        val failure = runCatching { read(classpath("lib:missing:1.0", beside)) }.exceptionOrNull()

        assertThat(failure).hasMessageThat().contains("lib:missing:1.0")
    }

    @Test
    fun `accepts a missing jar through identity transforms only until a transform changes the output file`() {
        step(IdentityTransform::class.java, "jar", "processed")
        step(IdentityTransform::class.java, "processed", CLASSES)
        step(StampTransform::class.java, "processed", "stamped")
        val classpath = project.configurations.create("releaseCompileClasspath")
        project.dependencies.add(classpath.name, beside)

        val handed = read(classpath.incoming.artifactView { it.attributes.attribute(TYPE, CLASSES) }.files)
        val stamped = runCatching { read(classpath.incoming.artifactView { it.attributes.attribute(TYPE, "stamped") }.files) }.exceptionOrNull()

        assertThat(handed).containsExactly(jar)
        assertThat(stamped).hasMessageThat().startsWith("Failed to transform beside.jar (project ':beside') to match attributes")
    }

    @Test
    fun `reports the class and missing member when Gradle internals prevent a classpath read`() {
        val lacking = NAMES.indices.filter { NAMES[it] != GRADLE.upstream }.map { renamed(it, "gone") }
        step(IdentityTransform::class.java, "jar", "processed")
        step(IdentityTransform::class.java, "processed", CLASSES)
        val given = classpath(beside)

        val failures = lacking.map { members -> runCatching { files(project.files(given), members) }.exceptionOrNull() }

        assertThat(failures.map { it?.javaClass }.distinct()).containsExactly(Unavailable::class.java)
        assertThat(
            failures.map {
                it?.message?.substringAfterLast(' ')
            }
        ).containsExactly("gone", "gone", "gone", "gone", "gone", "gone", "gone", "gone", "gone", "gone")
        assertThat(
            failures.first()
        ).hasMessageThat().isEqualTo("org.gradle.api.internal.file.collections.DefaultConfigurableFileCollection has no gone")
    }

    @Test
    fun `reports Unavailable when ArtifactVisitor lacks visitFile`() {
        val shaped = renamed(2, "visitArtifacts")
        handed(false)

        val failure = runCatching { files(classpath(beside), shaped) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(Unavailable::class.java)
        assertThat(failure).hasMessageThat().endsWith("ArtifactVisitor has no visitFile")
    }

    @Test
    fun `identifies a provider's task unless it has none or Gradle stores the link elsewhere`() {
        val task = checkout.project.tasks.register("compileKotlin")
        val made = task.map { it }.flatMap { checkout.project.provider { it.name } }
        val plain = checkout.project.provider { "none" }

        assertThat(producer(made, GRADLE)).isEqualTo("compileKotlin")
        assertThat(producer(task, GRADLE)).isEqualTo("compileKotlin")
        assertThat(producer("build/classes", GRADLE)).isNull()
        assertThat(runCatching { producer(plain, GRADLE) }.exceptionOrNull()).isInstanceOf(Unavailable::class.java)
        assertThat(runCatching { producer(made, renamed(10, "upstream")) }.exceptionOrNull()?.message)
            .isEqualTo("org.gradle.api.internal.provider.FlatMapProvider has no upstream")
    }
}

private val NAMES =
    listOf(
        "visitChildren",
        "artifacts",
        "visitFiles",
        "transformedArtifacts",
        "inputArtifact",
        "file",
        "previousTransformStepNode",
        "transformStep",
        "transform",
        "implementationClass",
        "provider",
    )

internal fun renamed(index: Int, name: String): Members {
    val names = NAMES.mapIndexed { at, held -> if (at == index) name else held }
    return Members(names[0], names[1], names[2], names[3], names[4], names[5], names[6], names[7], names[8], names[9], names[10])
}
