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
import com.toasttab.entangler.workspace.Worktrees
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.writeText

private const val ROOT = """{"path": ":", "dir": ""}"""
private const val APP =
    """{"path": ":app", "dir": "app", "compile": {"models": ["app/build/model/debug"]}, "compiles": ["compileDebugKotlin"],
        "sections": {"lint": {"agp": "9.5.1"}}}"""

private const val SCRIPTED_ROOT = """{"path": ":", "dir": "", "script": "build.gradle"}"""
private const val SCRIPTED_APP =
    """{"path": ":app", "dir": "app", "script": "app/build.gradle", "compile": {"models": ["app/build/model/debug"]},
        "compiles": ["compileDebugKotlin"], "sections": {"lint": {"agp": "9.5.1"}}}"""

private fun tasked(jar: Path): String =
    """{"path": ":app", "dir": "app", "compile": {"models": ["app/build/model/debug"]}, "compiles": ["compileDebugKotlin"],
        "sources": {"compileDebugKotlin": ["app/src/main/kotlin"]}, "classpaths": {"compileDebugKotlin": ["$jar"]},
        "outputs": {"compileDebugKotlin": "app/build/out/debug"}, "sections": {"lint": {"agp": "9.5.1"}}}"""

class CompiledTest(
    @param:TempDir private val temporary: Path
) {
    private val engine = SyncedEngine(temporary.resolve("engine"), ROOT, APP)
    private val module: Path = engine.synced.worktree.root.resolve("app")
    private val file: Path = module.resolve("src/main/kotlin").createDirectories().resolve("A.kt")
    private val compiled = Compiled(Worktrees(SPANS, Unwatched, USER_HOME), engine.wirings, engine.host, emptyList())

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
    fun `prints the file's module, variant, model and compile classpath`() {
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
        val jar = temporary.resolve("library.jar").createFile().toRealPath()
        val tasked = SyncedEngine(temporary.resolve("tasked"), ROOT, tasked(jar))
        val root = tasked.synced.worktree.root
        val source = root.resolve("app/src/main/kotlin").createDirectories().resolve("A.kt")
        val read = Compiled(Worktrees(SPANS, Unwatched, USER_HOME), tasked.wirings, tasked.host, emptyList())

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
    fun `reports that the classpath needs a sync after a build script change without requesting one`() {
        val scripted = SyncedEngine(temporary.resolve("scripted"), SCRIPTED_ROOT, SCRIPTED_APP)
        val main = scripted.synced.main
        val source = main.resolve("app/src/main/kotlin").createDirectories().resolve("A.kt")
        val read = Compiled(Worktrees(SPANS, Unwatched, USER_HOME), scripted.wirings, scripted.host, emptyList())
        main.resolve("app/build.gradle").writeText("// changed\n")

        val said = read.print(source, lint = false)
        val linted = read.print(source, lint = true)

        val waits = "a build script changed since the build was synced: what app/src/main compiles against is known once it is synced again"
        assertThat(listOf(said, linted).distinct()).containsExactly("app/src/main/kotlin/A.kt\n  none $waits\n")
        assertThat(scripted.wirings.underWay()).isEqualTo(0)
        assertThat(scripted.synced.runs(main)).isEqualTo(1)
    }

    @Test
    fun `waits for the current sync before printing file details`() {
        val scripted = SyncedEngine(temporary.resolve("scripted"), SCRIPTED_ROOT, SCRIPTED_APP)
        val main = scripted.synced.main
        val source = main.resolve("app/src/main/kotlin").createDirectories().resolve("A.kt")
        val read = Compiled(Worktrees(SPANS, Unwatched, USER_HOME), scripted.wirings, scripted.host, emptyList())
        main.resolve("app/build.gradle").writeText("// changed\n")
        scripted.wirings.need(scripted.synced.worktree, "app/src/main/kotlin/A.kt")

        val said = read.print(source, lint = false)

        assertThat(said)
            .isEqualTo(
                "app/src/main/kotlin/A.kt\n  none no worktree has built a lint model that covers app/src/main (the sync named no task that writes one)\n"
            )
        assertThat(scripted.synced.runs(main)).isEqualTo(2)
    }

    @Test
    fun `rejects relative paths without resolving them against the worker's directory`() {
        model()
        val relative = Path.of("").toAbsolutePath().relativize(file)

        assertThat(compiled.print(relative, lint = false))
            .isEqualTo("$relative: not an absolute path, and the worker does not know the directory it was typed in\n")
    }

    @Test
    fun `reports files outside a checkout without requesting a sync`() {
        val outside = temporary.resolve("outside").createDirectories().toRealPath().resolve("A.kt")

        assertThat(compiled.print(outside, lint = false)).isEqualTo("$outside: not in a git checkout with a Gradle wrapper\n")
        assertThat(engine.wirings.underWay()).isEqualTo(0)
    }
}
