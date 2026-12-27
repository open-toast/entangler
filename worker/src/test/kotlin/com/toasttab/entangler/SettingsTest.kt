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
