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
import com.toasttab.entangler.cli.Compiled
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val ROOT = """{"path": ":", "dir": ""}"""
private const val APP =
    """{"path": ":app", "dir": "app", "compile": {"models": ["app/build/model/debug"]}, "compiles": ["compileDebugKotlin"],
        "sections": {"lint": {"agp": "9.5.1"}}}"""

private fun tasked(jar: Path): String =
    """{"path": ":app", "dir": "app", "compile": {"models": ["app/build/model/debug"]}, "compiles": ["compileDebugKotlin"],
        "sources": {"compileDebugKotlin": ["app/src/main/kotlin"]}, "classpaths": {"compileDebugKotlin": ["$jar"]},
        "outputs": {"compileDebugKotlin": "app/build/out/debug"}, "sections": {"lint": {"agp": "9.5.1"}}}"""

class CompiledTest {
    private val engine = SyncedEngine(ROOT, APP)
    private val module: Path = engine.synced.worktree.root.resolve("app")
    private val file: Path = module.resolve("src/main/kotlin").createDirectories().resolve("A.kt")
    private val asked = mutableListOf<Pair<Worktree, String>>()
    private val compiled = Compiled(Worktrees(Unwatched), { worktree, relPath -> asked += worktree to relPath }, engine.host, emptyList())

    private fun model(): Path {
        val model = module.resolve("build/model/debug").createDirectories()
        model.resolve("module.xml").writeText("""<lint-module type="LIBRARY" bootClassPath="/sdk/android.jar" compileTarget="android-36"/>""")
        model.resolve("debug-artifact-dependencies.xml").writeText("""<dependencies><compile roots=""/></dependencies>""")
        model.resolve("debug-artifact-libraries.xml").writeText("<libraries/>")
        model.resolve("debug.xml").writeText(
            """<variant package="app" minSdkVersion="26" targetSdkVersion="36">
                <sourceProviders><sourceProvider javaDirectories="src/main/kotlin"/></sourceProviders>
                <artifact classOutputs="build/classes" type="MAIN"/>
            </variant>"""
        )
        return model
    }

    @Test
    fun `waits for build syncs before reporting the file's module, variant, model and compile classpath`() {
        val model = model()
        val classes = module.resolve("build/classes").createDirectories()

        val said = compiled.print(file, lint = false)

        assertThat(said).isEqualTo(
            """
            app/src/main/kotlin/A.kt
              module app
              variant debug
              modeled true
              origin $model
              boot /sdk/android.jar
              entry $classes
              friend $classes
              source ${file.parent}

            """.trimIndent()
        )
        assertThat(asked.map { it.second }).containsExactly("app/src/main/kotlin/A.kt")
    }

    @Test
    fun `names the unbuilt source set and its compile task`() {
        model()

        val said = compiled.print(file, lint = false)

        assertThat(said.lines()).contains("  unbuilt the debug classes of app (:app:compileDebugKotlin)")
        assertThat(said.lines().filter { it.startsWith("  entry ") }).isEmpty()
    }

    @Test
    fun `explains why the file has no classpath`() {
        assertThat(compiled.print(file, lint = false))
            .isEqualTo(
                "app/src/main/kotlin/A.kt\n  none no worktree has built a lint model that covers app/src/main (the sync named no task that writes one)\n"
            )
    }

    @Test
    fun `prints the synced compile task and classpath but uses the lint model for lint`() {
        val jar = Files.createTempFile("library", ".jar").toRealPath()
        val tasked = SyncedEngine(ROOT, tasked(jar))
        val root = tasked.synced.worktree.root
        val source = root.resolve("app/src/main/kotlin").createDirectories().resolve("A.kt")
        val read = Compiled(Worktrees(Unwatched), { _, _ -> }, tasked.host, emptyList())

        val said = read.print(source, lint = false)
        val linted = read.print(source, lint = true)

        assertThat(said.lines()).containsAtLeast("  task compileDebugKotlin", "  entry $jar", "  source ${source.parent}").inOrder()
        assertThat(said.lines()).contains("  unbuilt the debug classes of app (:app:compileDebugKotlin)")
        assertThat(linted)
            .isEqualTo(
                "app/src/main/kotlin/A.kt\n  none no worktree has built a lint model that covers app/src/main (the sync named no task that writes one)\n"
            )
    }

    @Test
    fun `reports files outside a checkout without requesting a sync`() {
        val outside = Files.createTempDirectory("outside").toRealPath().resolve("A.kt")

        assertThat(compiled.print(outside, lint = false)).isEqualTo("$outside: not in a git checkout with a Gradle wrapper\n")
        assertThat(asked).isEmpty()
    }
}
