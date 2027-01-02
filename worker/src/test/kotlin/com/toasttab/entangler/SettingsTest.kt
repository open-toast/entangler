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
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.readText

class SettingsTest(
    @TempDir temporary: Path
) {
    private val home = homeAt(temporary.resolve("settings").createDirectories().resolve("tool"))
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
    fun `uses the sync route from the environment or off for unknown values`() {
        val on = listOf("on", "ON", " true ", "yes", "1").map { Settings(home, mapOf("ENTANGLER_INCREMENTAL_SYNC" to it)).route() }
        val off = listOf("off", "false", "no", "0", "", "sometimes").map { Settings(home, mapOf("ENTANGLER_INCREMENTAL_SYNC" to it)).route() }
        val half = Settings(home, mapOf("ENTANGLER_INCREMENTAL_SYNC" to " Half "))

        assertThat(settings.route()).isEqualTo(SyncRoute.OFF)
        assertThat(settings.routeSource()).isEqualTo("the default")
        assertThat(on.toSet()).containsExactly(SyncRoute.ON)
        assertThat(off.toSet()).containsExactly(SyncRoute.OFF)
        assertThat(half.route()).isEqualTo(SyncRoute.HALF)
        assertThat(half.routeSource()).isEqualTo("ENTANGLER_INCREMENTAL_SYNC")
    }

    @Test
    fun `keeps a sync daemon per checkout only when requested by the environment`() {
        assertThat(settings.syncDaemonOwn).isFalse()
        assertThat(Settings(home, mapOf("ENTANGLER_SYNC_DAEMON" to " Own ")).syncDaemonOwn).isTrue()
        assertThat(Settings(home, mapOf("ENTANGLER_SYNC_DAEMON" to "shared")).syncDaemonOwn).isFalse()
        assertThat(settings.syncDaemonHeap).isNull()
        assertThat(Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_HEAP" to " 6g ")).syncDaemonHeap).isEqualTo("6g")
        assertThat(Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_HEAP" to "-Xmx6g -XX:x")).syncDaemonHeap).isNull()
        assertThat(Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_HEAP" to "300m")).syncDaemonHeap).isEqualTo("300m")
        assertThat(Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_HEAP" to "4096M")).syncDaemonHeap).isEqualTo("4096M")
        assertThat(
            listOf("200m", "64k", "0g").map {
                Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_HEAP" to it)).syncDaemonHeap
            }.toSet()
        ).containsExactly(null)
    }

    @Test
    fun `a saved route applies immediately and after restart unless the environment overrides it`() {
        val unknown = settings.route("sometimes")
        val saved = settings.route(" HALF")
        val later = Settings(home, emptyMap())
        val overridden = Settings(home, mapOf("ENTANGLER_INCREMENTAL_SYNC" to "off"))
        val unreadable = Settings(home, mapOf("ENTANGLER_INCREMENTAL_SYNC" to "sometimes"))

        assertThat(unknown).isNull()
        assertThat(saved).isEqualTo(SyncRoute.HALF)
        assertThat(home.route.readText()).isEqualTo("half\n")
        assertThat(settings.route()).isEqualTo(SyncRoute.HALF)
        assertThat(settings.routeSource()).isEqualTo("the saved setting")
        assertThat(later.route()).isEqualTo(SyncRoute.HALF)
        assertThat(overridden.route()).isEqualTo(SyncRoute.OFF)
        assertThat(overridden.routeSource()).isEqualTo("ENTANGLER_INCREMENTAL_SYNC")
        assertThat(overridden.route("on")).isEqualTo(SyncRoute.ON)
        assertThat(overridden.route()).isEqualTo(SyncRoute.OFF)
        assertThat(unreadable.route()).isEqualTo(SyncRoute.HALF)
        assertThat(unreadable.routeSource()).isEqualTo("the saved setting")
    }

    @Test
    fun `sync daemons stop after 30 idle minutes unless the environment overrides the timeout`() {
        val set = Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_IDLE_MINUTES" to "5"))
        val unreadable = Settings(home, mapOf("ENTANGLER_SYNC_DAEMON_IDLE_MINUTES" to "soon"))

        assertThat(settings.syncDaemonIdle).isEqualTo(Duration.ofMinutes(30))
        assertThat(set.syncDaemonIdle).isEqualTo(Duration.ofMinutes(5))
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
