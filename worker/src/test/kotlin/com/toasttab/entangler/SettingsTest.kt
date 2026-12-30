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
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.time.Duration
import kotlin.io.path.readText

class SettingsTest {
    private val home = homeAt(Files.createTempDirectory("settings").resolve("tool"))
    private val settings = Settings(home, emptyMap())

    @Test
    fun `mode defaults to on`() {
        assertThat(settings.mode()).isEqualTo(Mode.ON)
    }

    @Test
    fun `accepts mode names in any case and saves the mode for the next worker`() {
        assertThat(settings.mode("Off")).isEqualTo(Mode.OFF)

        assertThat(settings.mode()).isEqualTo(Mode.OFF)
        assertThat(home.mode.readText()).isEqualTo("off\n")
        assertThat(Settings(home, emptyMap()).mode()).isEqualTo(Mode.OFF)
    }

    @Test
    fun `keeps the current mode when the name is invalid`() {
        settings.mode("off")

        assertThat(settings.mode("quiet")).isNull()
        assertThat(settings.mode()).isEqualTo(Mode.OFF)
    }

    @Test
    fun `sync uses the Tooling API unless the environment disables it`() {
        val off = listOf("off", "OFF", " false ", "no", "0").map { Settings(home, mapOf("ENTANGLER_INCREMENTAL_SYNC" to it)).incrementalSync }
        val on = listOf("on", "true", "1", "").map { Settings(home, mapOf("ENTANGLER_INCREMENTAL_SYNC" to it)).incrementalSync }

        assertThat(settings.incrementalSync).isTrue()
        assertThat(off).containsExactly(false, false, false, false, false)
        assertThat(on).containsExactly(true, true, true, true)
    }

    @Test
    fun `sync daemons default to 8 GB of heap and a 30 minute idle timeout unless overridden by the environment`() {
        val set = Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_HEAP" to "6g", "ENTANGLER_SYNC_DAEMON_IDLE_MINUTES" to "5"))
        val unreadable = Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_HEAP" to "a lot", "ENTANGLER_SYNC_DAEMON_IDLE_MINUTES" to "soon"))

        assertThat(settings.syncDaemonHeap).isEqualTo("8g")
        assertThat(settings.syncDaemonIdle).isEqualTo(Duration.ofMinutes(30))
        assertThat(set.syncDaemonHeap).isEqualTo("6g")
        assertThat(set.syncDaemonIdle).isEqualTo(Duration.ofMinutes(5))
        assertThat(unreadable.syncDaemonHeap).isEqualTo("8g")
        assertThat(unreadable.syncDaemonIdle).isEqualTo(Duration.ofMinutes(30))
    }

    @Test
    fun `idle timeout defaults to 20 minutes and compiler retention to 8 sessions unless overridden by env`() {
        val set = Settings(home, mapOf("ENTANGLER_AGENT_IDLE_MINUTES" to "1", "ENTANGLER_AGENT_SESSIONS" to "0"))

        assertThat(settings.agentIdle).isEqualTo(Duration.ofMinutes(20))
        assertThat(settings.agentLimit).isEqualTo(8)
        assertThat(set.agentIdle).isEqualTo(Duration.ofMinutes(1))
        assertThat(set.agentLimit).isEqualTo(1)
    }

    @Test
    fun `reads a limit from the environment`() {
        assertThat(Settings(home, mapOf("ENTANGLER_EDIT_WAIT_MS" to "25")).editWait).isEqualTo(Duration.ofMillis(25))
        assertThat(settings.editWait).isEqualTo(Duration.ofMillis(400))
    }
}
