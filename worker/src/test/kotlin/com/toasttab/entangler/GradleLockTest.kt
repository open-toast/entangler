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
import com.toasttab.entangler.workspace.building
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes

private const val HOLDER = 4_711L

private fun checkout(directory: Path, lock: ByteArray?): Path {
    val root = directory.createDirectories().toRealPath()
    if (lock != null) {
        root.resolve(".gradle/buildOutputCleanup").createDirectories().resolve("buildOutputCleanup.lock").writeBytes(lock)
    }
    return root
}

class GradleLockTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `detects a Gradle build when a live process holds the build output lock`() {
        val asked = mutableListOf<Long>()
        val root = checkout(temporary, heldLock("$HOLDER"))

        val running = building(root) { asked.add(it) }

        assertThat(running).isTrue()
        assertThat(asked).containsExactly(HOLDER)
    }

    @Test
    fun `ignores a Gradle lock whose owner has exited`() {
        assertThat(building(checkout(temporary, heldLock("$HOLDER"))) { false }).isFalse()
    }

    @Test
    fun `reports no Gradle build if the lock is missing or unheld`() {
        val free = heldLock("$HOLDER").copyOf(LOCK_STATE)

        assertThat(building(checkout(temporary.resolve("free"), free)) { true }).isFalse()
        assertThat(building(checkout(temporary.resolve("unlocked"), null)) { true }).isFalse()
    }

    @Test
    fun `ignores unrecognized Gradle lock formats`() {
        val held = heldLock("$HOLDER")
        val state = held.copyOf().also { it[0] = 4 }
        val holder = held.copyOf().also { it[LOCK_STATE] = 4 }

        assertThat(building(checkout(temporary.resolve("state"), state)) { true }).isFalse()
        assertThat(building(checkout(temporary.resolve("holder"), holder)) { true }).isFalse()
        assertThat(building(checkout(temporary.resolve("daemon"), heldLock("a daemon"))) { true }).isFalse()
    }
}
