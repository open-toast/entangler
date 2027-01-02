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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.engine.Shadows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ShadowsTest(
    @param:TempDir private val temporary: Path
) {
    private val base = temporary.resolve("shadows").createDirectories()
    private var now = Duration.ZERO

    private fun shadows(idle: Duration): Shadows =
        Shadows(base, Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic, Instant::now), idle) { now }

    @Test
    fun `serializes access to a reused tree so each caller sees its own content`() {
        val shadows = shadows(Duration.ofMinutes(1))
        val inside = AtomicInteger()
        val overlaps = AtomicInteger()
        val threads = Executors.newFixedThreadPool(8)

        val read =
            threads
                .invokeAll(
                    List(64) { index ->
                        Callable {
                            shadows.kept("classpath", "app/src/A$index.kt", "class A$index\n") { shadow ->
                                if (inside.incrementAndGet() > 1) {
                                    overlaps.incrementAndGet()
                                }
                                shadow.file.readText().also { inside.decrementAndGet() }
                            }
                        }
                    }
                )
                .map { it.get() }
        threads.shutdown()

        assertThat(overlaps.get()).isEqualTo(0)
        assertThat(read).containsExactlyElementsIn(List(64) { "class A$it\n" }).inOrder()
    }

    @Test
    fun `keeps the tree after analysis but removes the analyzed file`() {
        val (root, file) =
            shadows(Duration.ofMinutes(1)).kept("classpath", "app/src/A.kt", "class A\n") {
                it.write("settings.xml", "<lint/>") to
                    it.file
            }

        assertThat(root.exists()).isTrue()
        assertThat(file.exists()).isFalse()
    }

    @Test
    fun `copies a previously analyzed file again when another file needs it as a neighbor`() {
        val shadows = shadows(Duration.ofMinutes(1))
        val source = temporary.resolve("sources").createDirectories().resolve("strings.xml").also { it.writeText("<resources/>") }
        val mirrored = "app/src/main/res/values-fr/strings.xml"
        shadows.kept("classpath", "app/src/main/res/values/strings.xml", "<resources/>") { it.mirror(source, mirrored) }
        shadows.kept("classpath", mirrored, "<resources/>") {}

        val copy = shadows.kept("classpath", "app/src/main/res/values/strings.xml", "<resources/>") { it.mirror(source, mirrored)?.exists() }

        assertThat(copy).isTrue()
    }

    @Test
    fun `removes the shadow copy when the original file is gone`() {
        val shadows = shadows(Duration.ofMinutes(1))
        val source = temporary.resolve("sources").createDirectories().resolve("lint.xml").also { it.writeText("<lint/>") }
        val target = "app/src/main/kotlin/A.kt"
        val copied = shadows.kept("classpath", target, "class A") { it.mirror(source, "config/lint.xml")?.exists() }
        source.deleteExisting()

        val gone =
            shadows.kept("classpath", target, "class A") {
                it.mirror(source, "config/lint.xml") to
                    it.root.resolve("config/lint.xml").exists()
            }

        assertThat(copied).isTrue()
        assertThat(gone).isEqualTo(null to false)
    }

    @Test
    fun `removes a stale copy when keep lists only the other files`() {
        val shadows = shadows(Duration.ofMinutes(1))
        val source = temporary.resolve("sources").createDirectories().resolve("ids.xml").also { it.writeText("<resources/>") }
        val resources = "app/src/main/res"
        val target = "$resources/layout/screen.xml"
        shadows.kept("classpath", target, "<merge/>") { shadow ->
            listOf("values/ids.xml", "values/old.xml").forEach { shadow.mirror(source, "$resources/$it") }
        }

        val left =
            shadows.kept("classpath", target, "<merge/>") { shadow ->
                shadow.keep(resources, listOf("$resources/values/ids.xml"))
                listOf("values/ids.xml", "values/old.xml", "layout/screen.xml").filter { shadow.root.resolve("$resources/$it").exists() }
            }

        assertThat(left).containsExactly("values/ids.xml", "layout/screen.xml")
    }

    @Test
    fun `deletes an idle tree and recreates it on the next request`() {
        val shadows = shadows(Duration.ofMillis(1))
        val settings = shadows.kept("classpath", "app/src/A.kt", "class A\n") { it.write("settings.xml", "<lint/>") }
        now += Duration.ofMillis(20)

        shadows.trim()

        assertThat(settings.exists()).isFalse()
        assertThat(shadows.kept("classpath", "app/src/A.kt", "class A\n") { it.write("settings.xml", "<lint/>").readText() })
            .isEqualTo("<lint/>")
    }

    @Test
    fun `release deletes a kept tree unless a run is using it`() {
        val shadows = shadows(Duration.ofMinutes(1))

        val during =
            shadows.kept("classpath", "app/src/A.kt", "class A\n") { shadow ->
                val settings = shadow.write("settings.xml", "<lint/>")
                thread { shadows.release("classpath") }.join()
                settings.exists()
            }
        val root = shadows.kept("classpath", "app/src/A.kt", "class A\n") { it.root }
        shadows.release("classpath")
        shadows.release("absent")

        assertThat(during).isTrue()
        assertThat(root.exists()).isFalse()
    }

    @Test
    fun `puts content at its path in a copy and deletes the copy later`() {
        lateinit var copy: Path

        val read = shadows(Duration.ofMinutes(1)).copy("app/src/A.kt", "class A\n") { it.also { file -> copy = file }.readText() }

        assertThat(read).isEqualTo("class A\n")
        assertThat(copy.toString()).endsWith("/app/src/A.kt")
        assertThat(copy.exists()).isFalse()
    }
}
