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
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.telling
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

private const val LOADS = "entangler.planted.loads"
private const val PROVIDER = "dev.detekt.api.RuleSetProvider"
private const val PLANTED = "package app\n\nclass Planted\n"

private class PlantedRules(
    val directory: Path
) {
    val jar: Path = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }

    val rules: Path by lazy {
        val work = directory.resolve("rules").createDirectories()
        val source =
            work.resolve("Planted.java").also {
                it.writeText(
                    """
                    import dev.detekt.api.Config;
                    import dev.detekt.api.Entity;
                    import dev.detekt.api.Finding;
                    import dev.detekt.api.Rule;
                    import dev.detekt.api.RuleName;
                    import dev.detekt.api.RuleSet;
                    import dev.detekt.api.RuleSetId;
                    import dev.detekt.api.RuleSetProvider;
                    import java.util.List;
                    import java.util.Map;
                    import org.jetbrains.kotlin.psi.KtClass;

                    public class Planted implements RuleSetProvider {
                        static {
                            System.setProperty("$LOADS", String.valueOf(Integer.getInteger("$LOADS", 0) + 1));
                        }

                        public RuleSetId getRuleSetId() { return new RuleSetId("planted"); }

                        public RuleSet instance() {
                            return new RuleSet(getRuleSetId(), Map.of(new RuleName("NamedPlanted"), config -> new NamedPlanted(config)));
                        }

                        public static class NamedPlanted extends Rule {
                            public NamedPlanted(Config config) { super(config, "Reports a class named Planted.", null); }

                            @Override
                            public void visitClass(KtClass declared) {
                                if ("Planted".equals(declared.getName())) {
                                    report(new Finding(Entity.Companion.atName(declared), "A class is named Planted.", List.of(), List.of()));
                                }
                                super.visitClass(declared);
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
            out.putNextEntry(JarEntry("META-INF/services/$PROVIDER"))
            out.write("Planted\n".toByteArray())
            out.closeEntry()
        }
        made
    }

    val turnedOn: Path = directory.resolve("planted.yml").also { it.writeText("planted:\n  NamedPlanted:\n    active: true\n") }
    val misspelled: Path = directory.resolve("misspelled.yml").also { it.writeText("style:\n  MagicNumber:\n    actve: true\n") }
}

private lateinit var compiled: PlantedRules

private fun planted(
    setup: String,
    config: Path = compiled.turnedOn,
    content: String = PLANTED,
    full: Boolean = false,
): ToolRequest<DetektSettings> =
    ToolRequest(
        path = compiled.directory.resolve("src/main/kotlin/app/Planted.kt").toString(),
        content = content,
        checkout = compiled.directory.toString(),
        environment = setup,
        limit = 4,
        settings =
        DetektSettings(
            full = full,
            errorsOnly = false,
            own = emptyList(),
            beside = emptyList(),
            configs = listOf(config.toString()),
            buildUponDefaultConfig = true,
            plugins = listOf(compiled.rules.toString()),
            pluginsName = "planted rules",
            classpath = listOf(compiled.jar.toString()),
            friends = emptyList(),
            jvmTarget = "21",
            compiler = DetektCompiler.PLAIN,
            baseline = null,
        ),
    )

private fun loads(): Int =
    Integer.getInteger(LOADS, 0)

class DetektSessionsTest {
    private var now: Instant = Instant.parse("2026-01-01T00:00:00Z")

    @BeforeEach
    fun forgetLoads() {
        System.clearProperty(LOADS)
    }

    @Test
    fun `runs rules from a build's custom rule jar when enabled in the configuration`() {
        DetektTool().use { tool ->
            val reply = tool.analyze(planted("light"))
            val typed = tool.analyze(planted("typed", full = true))
            val other = tool.analyze(planted("light", content = "package app\n\nclass Other\n"))

            assertThat(
                reply.findings.map {
                    "${it.rule} ${it.line}: ${it.message}"
                }
            ).containsExactly("NamedPlanted 3: A class is named Planted.")
            assertThat(typed.findings.map { it.rule }).containsExactly("NamedPlanted")
            assertThat(other.findings.map { it.rule }).doesNotContain("NamedPlanted")
        }
    }

    @Test
    fun `setups share rule jars until all are released, then the next setup reloads them`() {
        DetektTool().use { tool ->
            tool.analyze(planted("one"))
            tool.analyze(planted("two", full = true))
            val shared = loads()
            val kept = tool.count()

            val released = tool.release(listOf("one", "two", "never built"))
            val after = tool.analyze(planted("one"))

            assertThat(shared).isEqualTo(1)
            assertThat(kept).isEqualTo(2)
            assertThat(released).isEqualTo(2)
            assertThat(after.reused).isFalse()
            assertThat(loads()).isEqualTo(2)
            assertThat(tool.count()).isEqualTo(1)
        }
    }

    @Test
    fun `tools in one class loader share rule jars until all close, then the next tool reloads them`() {
        DetektTool().use { first ->
            DetektTool().use { second ->
                first.analyze(planted("one"))
                second.analyze(planted("one"))
            }
            first.analyze(planted("two"))
        }
        val shared = loads()

        DetektTool().use { it.analyze(planted("one")) }

        assertThat(shared).isEqualTo(1)
        assertThat(loads()).isEqualTo(2)
    }

    @Test
    fun `a configuration failure fails the request, caches no session and releases the rule jars`() {
        DetektTool().use { tool ->
            val failed = runCatching { tool.analyze(planted("one", compiled.misspelled)) }
            val kept = tool.count()
            val loaded = loads()

            val next = tool.analyze(planted("one"))

            assertThat(failed.exceptionOrNull()).hasMessageThat().contains("actve")
            assertThat(kept).isEqualTo(0)
            assertThat(loaded).isEqualTo(1)
            assertThat(next.reused).isFalse()
            assertThat(loads()).isEqualTo(2)
        }
    }

    @Test
    fun `a failed request without type resolution drops its setup and the next request rebuilds it`() {
        DetektTool().use { tool ->
            val light = planted("light")
            val broken = Files.writeString(shared.resolve("broken-baseline.xml"), "not a baseline")
            val settings = light.settings
            val baselined =
                DetektSettings(
                    full = false,
                    errorsOnly = false,
                    own = emptyList(),
                    beside = emptyList(),
                    configs = settings.configs,
                    buildUponDefaultConfig = true,
                    plugins = settings.plugins,
                    pluginsName = settings.pluginsName,
                    classpath = settings.classpath,
                    friends = emptyList(),
                    jvmTarget = "21",
                    compiler = DetektCompiler.PLAIN,
                    baseline = broken.toString(),
                )
            tool.analyze(light)

            val failed = runCatching { tool.analyze(ToolRequest(light.path, light.content, light.checkout, "light", 4, baselined)) }
            val kept = tool.count()
            val next = tool.analyze(light)

            assertThat(failed.isFailure).isTrue()
            assertThat(kept).isEqualTo(0)
            assertThat(next.reused).isFalse()
            assertThat(tool.analyze(light).reused).isTrue()
        }
    }

    @Test
    fun `trimming closes only setups idle longer than the limit`() {
        DetektTool({ now }, Leftovers.KNOWN, printing(), telling(), {}, ::Superseded).use { tool ->
            tool.analyze(planted("old"))
            tool.analyze(planted("old typed", full = true))
            now += Duration.ofMinutes(10)
            tool.analyze(planted("recent"))
            now += Duration.ofMinutes(1)

            val untouched = tool.trim(Duration.ofMinutes(30))
            val closed = tool.trim(Duration.ofMinutes(5))

            assertThat(untouched).isEqualTo(0)
            assertThat(closed).isEqualTo(2)
            assertThat(tool.count()).isEqualTo(1)
            assertThat(tool.analyze(planted("recent")).reused).isTrue()
            assertThat(tool.analyze(planted("old")).reused).isFalse()
        }
    }

    @Test
    fun `reuses the type resolution setup after successful cleanup and closes it if cleanup fails`() {
        val known =
            DetektTool({ now }, Leftovers.KNOWN, printing(), telling(), {}, ::Superseded).use { tool ->
                listOf(tool.analyze(planted("typed", full = true)).reused, tool.count())
            }
        val unknown =
            DetektTool({ now }, Leftovers(listOf("absent.SessionCache"), emptyList()), printing(), telling(), {}, ::Superseded).use { tool ->
                tool.analyze(planted("typed", full = true))
                listOf(tool.analyze(planted("typed", full = true)).reused, tool.count())
            }

        assertThat(known).containsExactly(false, 1).inOrder()
        assertThat(unknown).containsExactly(false, 0).inOrder()
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun compile() {
            compiled = PlantedRules(shared)
        }
    }
}
