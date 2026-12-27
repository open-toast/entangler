package com.toasttab.entangler.regression

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val SPACES = Regex("[ \\n]+")

class ScratchTest {
    @Test
    fun `scratch file matches the Kotlin class name and module package`() {
        assertThat(Scratch.RELATIVE).isEqualTo("app/src/main/kotlin/com/example/todo/EntanglerRegression.kt")
        assertThat(Scratch.SOURCE_DIRECTORY).endsWith(Scratch.PACKAGE.replace('.', '/'))
        assertThat(Scratch.SOURCE_DIRECTORY).startsWith(Scratch.MODULE.removePrefix(":") + "/src/main/")
        listOf(Scratch.PROBLEMS, Scratch.TYPED_PROBLEMS, Scratch.CLEAN, Scratch.UNFORMATTED, Scratch.CONFLICTED).forEach {
            assertThat(it).startsWith("package ${Scratch.PACKAGE}\n")
            assertThat(it).contains("class ${Scratch.NAME} {\n")
            assertThat(it).endsWith("}\n")
        }
    }

    @Test
    fun `typed problems add a safe call on a non-null value to the other problems`() {
        val added = "\n    fun length(text: String): Int = text?.length ?: 0\n"

        assertThat(Scratch.TYPED_PROBLEMS).isEqualTo(Scratch.PROBLEMS.removeSuffix("}\n") + added + "}\n")
    }

    @Test
    fun `unformatted content differs from clean content only in spacing on one line`() {
        val clean = Scratch.CLEAN.lines()
        val unformatted = Scratch.UNFORMATTED.lines()
        val differing = clean.indices.filter { clean[it] != unformatted[it] }

        assertThat(unformatted).hasSize(clean.size)
        assertThat(differing).hasSize(1)
        assertThat(Scratch.UNFORMATTED.replace(SPACES, "")).isEqualTo(Scratch.CLEAN.replace(SPACES, ""))
    }

    @Test
    fun `clean content documents the class and function and uses APIs available at the app's minimum SDK`() {
        assertThat(Scratch.CLEAN.lines().filter { it.trim().startsWith("/**") }).hasSize(2)
        assertThat(Scratch.CLEAN).doesNotContain("java.time")
        assertThat(Scratch.PROBLEMS).contains("java.time.Instant.now()")
        assertThat(Scratch.PROBLEMS).doesNotContain("/**")
    }

    @Test
    fun `conflicted content wraps both versions of the problem function in conflict markers`() {
        val expected =
            """
            package com.example.todo

            class EntanglerRegression {
            <<<<<<< HEAD
                fun now(): Long = java.time.Instant.now().toEpochMilli()
            =======
                fun now(): Long = 0
            >>>>>>> other
            }

            """.trimIndent()

        assertThat(Scratch.CONFLICTED).isEqualTo(expected)
    }

    @Test
    fun `tells the agent to skip the check and format tasks the analyzers cover`() {
        assertThat(Scratch.CHECK_TASKS).containsExactly("spotlessCheck", "detekt").inOrder()
        assertThat(Scratch.FORMAT_TASK).isEqualTo("spotlessApply")
        assertThat(Scratch.ANALYZERS).containsExactly("lint", "detekt-tr", "detekt", "spotless").inOrder()
    }
}
