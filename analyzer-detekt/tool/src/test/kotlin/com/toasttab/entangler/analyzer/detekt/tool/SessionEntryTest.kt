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

package com.toasttab.entangler.analyzer.detekt.tool

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.ENTERED
import com.toasttab.entangler.analyzer.api.Entered
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private const val AT_ONCE = 8

private class EnteringRules(
    val directory: Path
) {
    val jar: Path = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }

    val rules: Path by lazy {
        val work = directory.resolve("rules").createDirectories()
        val source =
            work.resolve("Entering.java").also {
                it.writeText(
                    """
                    import dev.detekt.api.Config;
                    import dev.detekt.api.Rule;
                    import dev.detekt.api.RuleName;
                    import dev.detekt.api.RuleSet;
                    import dev.detekt.api.RuleSetId;
                    import dev.detekt.api.RuleSetProvider;
                    import java.util.Map;
                    import java.util.function.Function;
                    import org.jetbrains.kotlin.psi.KtFile;

                    public class Entering implements RuleSetProvider {
                        public RuleSetId getRuleSetId() { return new RuleSetId("entering"); }

                        public RuleSet instance() {
                            return new RuleSet(getRuleSetId(), Map.of(new RuleName("Enters"), config -> new Enters(config)));
                        }

                        public static class Enters extends Rule {
                            public Enters(Config config) { super(config, "Tells which thread reads a file.", null); }

                            @Override
                            @SuppressWarnings("unchecked")
                            public void visitKtFile(KtFile file) {
                                Function<Object, Runnable> entered = (Function<Object, Runnable>) System.getProperties().get("$ENTERED");
                                Runnable leave = entered.apply(file.getProject());
                                try {
                                    super.visitKtFile(file);
                                } finally {
                                    leave.run();
                                }
                            }
                        }
                    }
                    """.trimIndent()
                )
            }
        val output = work.resolve("classes").createDirectories()
        val classpath = System.getProperty("java.class.path")
        val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-cp", classpath, "-d", output.toString(), source.toString())
        check(exit == 0) { "javac failed" }
        val made = work.resolve("rules.jar")
        JarOutputStream(made.outputStream()).use { out ->
            Files.list(output).use { listed -> listed.filter { it.isRegularFile() }.toList() }.forEach { compiled ->
                out.putNextEntry(JarEntry(compiled.fileName.toString()))
                out.write(compiled.readBytes())
                out.closeEntry()
            }
            out.putNextEntry(JarEntry("META-INF/services/dev.detekt.api.RuleSetProvider"))
            out.write("Entering\n".toByteArray())
            out.closeEntry()
        }
        made
    }

    val turnedOn: Path = directory.resolve("entering.yml").also { it.writeText("entering:\n  Enters:\n    active: true\n") }
}

private lateinit var compiled: EnteringRules

private fun request(setup: String, full: Boolean, index: Int): ToolRequest<DetektSettings> =
    ToolRequest(
        path = compiled.directory.resolve("src/main/kotlin/app/Read$index.kt").toString(),
        content = "package app\n\nclass Read$index(val name: String)\n",
        checkout = compiled.directory.toString(),
        environment = setup,
        limit = 4,
        settings =
        DetektSettings(
            full = full,
            errorsOnly = false,
            own = emptyList(),
            beside = emptyList(),
            configs = listOf(compiled.turnedOn.toString()),
            buildUponDefaultConfig = true,
            plugins = listOf(compiled.rules.toString()),
            pluginsName = "entering rules",
            classpath = listOf(compiled.jar.toString()),
            friends = emptyList(),
            jvmTarget = "21",
            compiler = DetektCompiler.PLAIN,
            baseline = null,
        ),
    )

private fun together(tool: DetektTool, requests: List<ToolRequest<DetektSettings>>): Pair<Entered, List<ToolReply>> {
    val replies = ConcurrentHashMap<Int, Result<ToolReply>>()
    val threads = requests.mapIndexed { index, request -> Thread { replies[index] = runCatching { tool.analyze(request) } } }
    Entered { emptyList() }.install { requests.distinctBy { it.environment }.forEach(tool::analyze) }
    val entered = Entered { threads }
    entered.install {
        threads.forEach(Thread::start)
        threads.forEach(Thread::join)
    }
    return entered to requests.indices.map { replies.getValue(it).getOrThrow() }
}

class SessionEntryTest {
    @Test
    fun `serializes requests in one compiler session for the same setup with type resolution`() {
        DetektTool().use { tool ->
            val (entered, replies) = together(tool, List(AT_ONCE) { request("typed", true, it) })

            assertThat(replies.flatMap { it.errors }).isEmpty()
            assertThat(listOf(entered.sessions, entered.most)).containsExactly(1, 1).inOrder()
        }
    }

    @Test
    fun `serializes requests in one compiler session for the same setup without type resolution`() {
        DetektTool().use { tool ->
            val (entered, _) = together(tool, List(AT_ONCE) { request("light", false, it) })

            assertThat(listOf(entered.sessions, entered.most)).containsExactly(1, 1).inOrder()
        }
    }

    @Test
    fun `different setups each serialize requests in their own compiler session`() {
        DetektTool().use { tool ->
            val setups = listOf("typed one" to true, "typed two" to true, "light one" to false, "light two" to false)
            val requests = List(AT_ONCE) { index -> setups[index % setups.size].let { (setup, full) -> request(setup, full, index) } }

            val (entered, _) = together(tool, requests)

            assertThat(listOf(entered.sessions, entered.most)).containsExactly(setups.size, 1).inOrder()
        }
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun compile() {
            compiled = EnteringRules(shared)
        }
    }
}
