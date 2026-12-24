package com.toasttab.entangler

import com.toasttab.entangler.session.gradleTasks
import kotlin.test.Test
import kotlin.test.assertEquals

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
    fun `finds no tasks in a command that only mentions Gradle files`() {
        assertEquals(emptyList(), gradleTasks("cat build.gradle && ls gradle/ && git add settings.gradle.kts && cd gradle && pwd"))
    }
}
