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
import java.io.File

private val TYPE = Attribute.of("artifactType", String::class.java)
private const val CLASSES = "android-classes-jar"

class LibrariesTest {
    private val checkout = Checkout()
    private val project = checkout.project
    private val beside = checkout.child("beside").also { it.pluginManager.apply("java-library") }
    private val jar = File(checkout.root, "beside/build/libs/beside.jar")

    private fun transformed(transform: Class<out TransformAction<TransformParameters.None>>) {
        project.dependencies.registerTransform(transform) {
            it.from.attribute(TYPE, "jar")
            it.to.attribute(TYPE, CLASSES)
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

        val read = files(project.files("/sdk/android.jar", classpath(library("first.jar"), beside, after)))

        assertThat(read).containsExactly(File("/sdk/android.jar"), File(checkout.root, "libs/first.jar"), jar, written).inOrder()
    }

    @Test
    fun `uses the unbuilt project classes path in place of Gradle's empty directory`() {
        handed(true)

        val given = classpath(beside)

        assertThat(given.files.map { it.name }).containsExactly("empty")
        assertThat(files(given)).containsExactly(jar)
    }

    @Test
    fun `uses Gradle's transform result for an existing jar`() {
        transformed(StampTransform::class.java)
        jar.parentFile.mkdirs()
        jar.writeText("classes")

        val given = classpath(library("first.jar"), beside)

        assertThat(files(given).map { it.name }).containsExactly("stamped-first.jar", "stamped-beside.jar").inOrder()
        assertThat(files(given)).isEqualTo(given.files.toList())
    }

    @Test
    fun `fails if Gradle would transform a missing jar into a different file`() {
        transformed(StampTransform::class.java)

        val failure = runCatching { files(classpath(beside)) }.exceptionOrNull()

        assertThat(failure).isInstanceOf(Unwritten::class.java)
        assertThat(failure).hasMessageThat().isEqualTo("$jar is not written, and what Gradle transforms it to is not known until it is")
    }

    @Test
    fun `propagates Gradle transform failures unrelated to missing files`() {
        transformed(BrokenTransform::class.java)
        jar.parentFile.mkdirs()
        jar.writeText("classes")

        val failure = runCatching { files(classpath(beside)) }.exceptionOrNull()

        assertThat(failure).hasMessageThat().startsWith("Failed to transform beside.jar (project ':beside') to match attributes")
    }

    @Test
    fun `a missing project jar does not hide an unresolved dependency`() {
        handed(false)

        val failure = runCatching { files(classpath("lib:missing:1.0", beside)) }.exceptionOrNull()

        assertThat(failure).hasMessageThat().contains("lib:missing:1.0")
    }
}
