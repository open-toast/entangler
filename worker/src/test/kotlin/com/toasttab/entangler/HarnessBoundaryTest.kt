package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText

private val NAMED = Regex("(?i)claude|codex")

class HarnessBoundaryTest {
    @Test
    fun `only harnesses and their registry name specific harnesses`() {
        val sources = Path.of("src/main/kotlin/com/toasttab/entangler")
        val naming =
            Files.walk(sources).use { files ->
                files.filter {
                    it.toString().endsWith(".kt") && NAMED.containsMatchIn(it.readText())
                }.map { sources.relativize(it).toString() }.toList()
            }

        assertThat(naming).containsExactly("Main.kt", "harness/ClaudeCode.kt", "harness/Codex.kt", "harness/HookHarness.kt")
    }
}
