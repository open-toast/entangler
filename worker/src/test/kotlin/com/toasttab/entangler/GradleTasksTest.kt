package com.toasttab.entangler

import com.toasttab.entangler.session.gradleTasks
import com.toasttab.entangler.session.withoutTasks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

private val CHECKS = setOf("spotlessCheck", "detekt")
private val FORMATS = setOf("spotlessApply")

private fun without(command: String): String? =
    withoutTasks(command, CHECKS, FORMATS, "format")

class GradleTasksTest {
    @Test
    fun `strips project paths from task names`() {
        val command = "./gradlew :sample:utils:spotlessApply :sample:utils:testDebugUnitTest --tests 'com.example.sample.ledger.*' --no-watch-fs -q"

        assertEquals(listOf("spotlessApply", "testDebugUnitTest"), gradleTasks(command))
    }

    @Test
    fun `skips option values and excluded tasks`() {
        val command = "cd /repo && ./gradlew -p build-tools spotlessApply check -x detekt 2>&1 | tail -5"

        assertEquals(listOf("spotlessApply", "check"), gradleTasks(command))
    }

    @Test
    fun `collects tasks from every invocation in a command`() {
        assertEquals(listOf("detekt", "lint"), gradleTasks("gradle detekt; ./gradlew --no-daemon lint && echo done"))
    }

    @Test
    fun `detects Gradle after an environment assignment, wrapper or opening parenthesis`() {
        assertEquals(listOf("detekt"), gradleTasks("GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt"))
        assertEquals(listOf("lint"), gradleTasks("(cd /repo && /repo/gradlew lint)"))
    }

    @Test
    fun `ignores Gradle inside quoted strings and heredocs`() {
        assertEquals(emptyList(), gradleTasks("""claude -p "then run: ./gradlew :app:spotlessCheck :app:detekt ." --model x"""))
        assertEquals(emptyList(), gradleTasks("git commit -m 'run ./gradlew detekt first'; echo ./gradlew lint"))
        assertEquals(listOf("check"), gradleTasks("cat > notes.md <<'EOF' && ./gradlew check\nrun\n./gradlew detekt\nEOF\n"))
    }

    @Test
    fun `removes tasks without changing the rest of the command`() {
        val command = "cd /r && ./gradlew :m:spotlessCheck :m:detekt :m:testDebugUnitTest --tests 'a.*' 2>&1 | tail -5"

        assertEquals("cd /r && ./gradlew :m:testDebugUnitTest --tests 'a.*' 2>&1 | tail -5", without(command))
    }

    @Test
    fun `replaces a Gradle invocation with true when no tasks remain`() {
        assertEquals("cd /r && true 2>&1 | tail -5; echo done", without("cd /r && ./gradlew :m:spotlessCheck :m:detekt 2>&1 | tail -5; echo done"))
        assertEquals("true", without("GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt --no-daemon"))
    }

    @Test
    fun `replaces a formatting task with the formatter in place`() {
        assertEquals("format && ./gradlew -p tools check > log 2>&1; rc=${'$'}?", without("./gradlew -p tools spotlessApply check > log 2>&1; rc=${'$'}?"))
        assertEquals("cd /r && format", without("cd /r && ./gradlew spotlessApply"))
        assertEquals("format && ./gradlew test", without("./gradlew spotlessApply detekt test"))
    }

    @Test
    fun `leaves tasks with task-specific options to Gradle`() {
        assertEquals(listOf("spotlessCheck"), gradleTasks("./gradlew spotlessCheck detekt --auto-correct"))
        assertEquals("./gradlew detekt --continue --rerun", without("./gradlew spotlessCheck detekt --continue --rerun"))
        assertNull(without("./gradlew detekt --dry-run"))
    }

    @Test
    fun `leaves the entire dry run to Gradle`() {
        assertEquals(emptyList(), gradleTasks("./gradlew -m testDebugUnitTest detekt"))
        assertNull(without("./gradlew spotlessCheck detekt testDebugUnitTest --dry-run"))
    }

    @Test
    fun `removes a task followed only by global Gradle options`() {
        assertEquals("./gradlew --continue -Pfast -x lint --console=plain test", without("./gradlew detekt --continue -Pfast -x lint --console=plain test"))
    }

    @Test
    fun `skips potential option values when looking for tasks`() {
        assertEquals(emptyList(), gradleTasks("./gradlew help --task detekt"))
        assertNull(without("./gradlew --some-option detekt"))
        assertEquals("true", without("./gradlew --offline -Dkotlin.daemon=false --max-workers=2 detekt"))
    }

    @Test
    fun `keeps Gradle for a task with its own option after removing the other tasks`() {
        assertEquals("./gradlew connectedCheck --flavor demo", without("./gradlew spotlessCheck connectedCheck --flavor demo"))
    }

    @Test
    fun `leaves commands without any targeted tasks unchanged`() {
        assertNull(without("./gradlew :app:assembleDebug && git commit -m 'run ./gradlew detekt'"))
        assertNull(without("cat > notes.md <<'EOF'\n./gradlew detekt\nEOF\n"))
    }

    @Test
    fun `finds no tasks in a command that only mentions Gradle files`() {
        assertEquals(emptyList(), gradleTasks("cat build.gradle && ls gradle/ && git add settings.gradle.kts && cd gradle && pwd"))
    }
}
