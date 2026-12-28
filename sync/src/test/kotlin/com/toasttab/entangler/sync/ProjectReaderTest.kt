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

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class ProjectReaderTest {
    private val checkout = Checkout()
    private val project = checkout.project

    @Test
    fun `reports only project metadata when no analysis is configured`() {
        assertThat(checkout.reported()).containsExactly(
            "path", ":",
            "dir", "",
            "script", null,
            "sets", emptyList<String>(),
            "included", emptyList<String>(),
            "detekt", null,
            "lint", null,
            "spotless", null,
            "buf", null,
            "offers", emptyList<Any>(),
            "classes", emptyList<String>(),
            "tasks", emptyMap<String, Any>(),
            "umbrellas", emptyList<String>()
        )
        assertThat(checkout.reader().read().states).isEmpty()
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
        assertThat(reported["classes"]).isEqualTo(listOf("build/classes/java/main"))
    }

    @Test
    fun `reports no classes when sourceSets has the wrong type`() {
        project.extensions.add("sourceSets", "not source sets")

        assertThat(checkout.reported()["classes"]).isEqualTo(emptyList<String>())
    }
}
