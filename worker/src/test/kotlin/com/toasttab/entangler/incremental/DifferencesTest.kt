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

package com.toasttab.entangler.incremental

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private const val ROOT = """{"path":":","script":"build.gradle","read":"aa","gradle":{"version":"9.9.4","isolated":true}}"""

class DifferencesTest {
    private fun app(plugins: String, sections: String = "{}", read: String = "bb"): String =
        """{"path":":app","script":"app/build.gradle","read":"$read","plugins":[$plugins],"sections":$sections}"""

    @Test
    fun `identical sync results have no differences`() {
        val files = mapOf("%.json" to ROOT, "%app.json" to app("\"java\""), "shared/steps/one.json" to "[1]")

        assertThat(differences(files, files.toMap())?.none).isTrue()
    }

    @Test
    fun `reports differences by project and field or by file for shared data, without values`() {
        val tooling = mapOf("%.json" to ROOT, "%app.json" to app("\"java\""), "shared/steps/one.json" to "[1]", "%gone.json" to "{}")
        val task =
            mapOf(
                "%.json" to ROOT,
                "%app.json" to app("\"java\",\"secret-plugin\"", """{"lint":{"jar":"x"}}"""),
                "shared/steps/one.json" to "[2]",
                "%lib%core.json" to "{}",
            )

        val found = differences(tooling, task)?.content

        assertThat(found)
            .containsExactly(
                ":app",
                listOf("plugins", "sections"),
                ":gone",
                listOf("not reported by the task"),
                ":lib:core",
                listOf("not reported through the Tooling API"),
                "shared/steps/one",
                listOf("unreadable"),
            )
        assertThat(found.toString()).doesNotContain("secret")
    }

    @Test
    fun `ignores Gradle's unpack directory and lint variant order`() {
        val one = """{"lint":{"variants":{"debug":["a","b"],"release":["c"]},"jar":"/g-bin/abc123/x.jar"},"other":[2,1]}"""
        val other = """{"lint":{"jar":"/g-bin/def456/x.jar","variants":{"release":["c"],"debug":["b","a"]}},"other":[2,1]}"""
        val reordered = """{"lint":{"variants":{"debug":["a","b"],"release":["c"]},"jar":"x"},"other":[1,2]}"""
        val plain = """{"lint":{"variants":{"debug":["a","b"],"release":["c"]},"jar":"x"},"other":[2,1]}"""

        assertThat(differences(mapOf("%app.json" to app("", one)), mapOf("%app.json" to app("", other)))?.none).isTrue()
        assertThat(
            differences(mapOf("%app.json" to app("", plain)), mapOf("%app.json" to app("", reordered)))?.content
        ).containsExactly(":app", listOf("sections"))
    }

    @Test
    fun `compares unexpected section, lint section and variant layouts as is`() {
        val odd = listOf("[1]", """{"lint":[1]}""", """{"lint":{"variants":[1]}}""", """{"lint":{"variants":{"debug":1}}}""")

        odd.forEach { sections ->
            assertThat(differences(mapOf("%app.json" to app("", sections)), mapOf("%app.json" to app("", sections)))?.none).isTrue()
            assertThat(
                differences(mapOf("%app.json" to app("", sections)), mapOf("%app.json" to app("", "{}")))?.content
            ).containsExactly(":app", listOf("sections"))
        }
    }

    @Test
    fun `reports order-only changes at any depth separately from content changes`() {
        val one = """{"tasks":{"lint":["lint"],"detekt":["detekt","typed"]},"sources":{"compileKotlin":["a","b"]},"compiles":["x"]}"""
        val other = """{"tasks":{"detekt":["typed","detekt"],"lint":["lint"]},"sources":{"compileKotlin":["a","c"]},"compiles":["x"]}"""

        val found = differences(mapOf("%app.json" to one, "%.json" to ROOT), mapOf("%app.json" to other, "%.json" to ROOT))

        assertThat(found?.order).containsExactly(":app", listOf("tasks"))
        assertThat(found?.content).containsExactly(":app", listOf("sources"))
        assertThat(found?.none).isFalse()
        assertThat(differences(mapOf("%app.json" to one), mapOf("%app.json" to one))?.order).isEmpty()
    }

    @Test
    fun `skips comparison if syncs read different build scripts`() {
        val tooling = mapOf("%.json" to ROOT, "%app.json" to app("\"java\"", read = "bb"))
        val task = mapOf("%.json" to ROOT, "%app.json" to app("\"java\",\"kotlin\"", read = "cc"))

        assertThat(differences(tooling, task)).isNull()
    }
}
