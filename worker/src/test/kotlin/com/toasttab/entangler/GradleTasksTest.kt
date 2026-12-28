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
import com.toasttab.entangler.session.gradleTaskPaths
import com.toasttab.entangler.session.gradleTasks
import org.junit.jupiter.api.Test

class GradleTasksTest {
    @Test
    fun `strips project paths from task names`() {
        val command =
            "./gradlew :sample:utils:spotlessApply :sample:utils:testDebugUnitTest " +
                "--tests 'com.example.sample.ledger.*' --no-watch-fs -q"

        assertThat(gradleTasks(command)).containsExactly("spotlessApply", "testDebugUnitTest").inOrder()
    }

    @Test
    fun `also lists tasks with the project paths used in the command`() {
        assertThat(gradleTaskPaths("./gradlew :app:lintDebug lint -x :app:detekt")).containsExactly(":app:lintDebug", "lint").inOrder()
    }

    @Test
    fun `skips option values and excluded tasks`() {
        val command = "cd /repo && ./gradlew --console plain spotlessApply check -x detekt 2>&1 | tail -5"

        assertThat(gradleTasks(command)).containsExactly("spotlessApply", "check").inOrder()
        assertThat(gradleTasks("./gradlew help --task detekt")).containsExactly("help")
    }

    @Test
    fun `ignores Gradle requests directed at another directory`() {
        assertThat(gradleTasks("./gradlew -p build-tools spotlessApply")).isEmpty()
        assertThat(gradleTasks("./gradlew --project-dir ../other detekt; ./gradlew lint")).containsExactly("lint")
    }

    @Test
    fun `collects tasks from every invocation in a command`() {
        assertThat(gradleTasks("gradle detekt; ./gradlew --no-daemon lint && echo done")).containsExactly("detekt", "lint").inOrder()
    }

    @Test
    fun `detects Gradle after an environment assignment, wrapper or opening parenthesis`() {
        assertThat(gradleTasks("GRADLE_OPTS=-Xmx2g timeout 600 ./gradlew detekt")).containsExactly("detekt")
        assertThat(gradleTasks("(cd /repo && /repo/gradlew lint)")).containsExactly("lint")
    }

    @Test
    fun `ignores Gradle inside quoted strings and heredocs`() {
        assertThat(gradleTasks("""claude -p "then run: ./gradlew :app:spotlessCheck :app:detekt ." --model x""")).isEmpty()
        assertThat(gradleTasks("git commit -m 'run ./gradlew detekt first'; echo ./gradlew lint")).isEmpty()
        assertThat(gradleTasks("cat > notes.md <<'EOF' && ./gradlew check\nrun\n./gradlew detekt\nEOF\n")).containsExactly("check")
    }

    @Test
    fun `finds no tasks in a command that only mentions Gradle files`() {
        assertThat(gradleTasks("cat build.gradle && ls gradle/ && git add settings.gradle.kts && cd gradle && pwd")).isEmpty()
    }
}
