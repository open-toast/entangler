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
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private val directory = Files.createTempDirectory("source-origin")
private val stdlib = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toString()

private const val RULE =
    """
    package planted

    import dev.detekt.api.Config
    import dev.detekt.api.Entity
    import dev.detekt.api.Finding
    import dev.detekt.api.RequiresAnalysisApi
    import dev.detekt.api.Rule
    import dev.detekt.api.RuleName
    import dev.detekt.api.RuleSet
    import dev.detekt.api.RuleSetId
    import dev.detekt.api.RuleSetProvider
    import org.jetbrains.kotlin.analysis.api.analyze
    import org.jetbrains.kotlin.analysis.api.resolution.successfulFunctionCallOrNull
    import org.jetbrains.kotlin.analysis.api.resolution.symbol
    import org.jetbrains.kotlin.analysis.api.symbols.KaSymbolOrigin
    import org.jetbrains.kotlin.psi.KtCallExpression

    class Origins : RuleSetProvider {
        override val ruleSetId = RuleSetId("origins")

        override fun instance() = RuleSet(ruleSetId, mapOf(RuleName("CallOutsideSources") to { config: Config -> CallOutsideSources(config) }))
    }

    class CallOutsideSources(config: Config) : Rule(config, "Reports a call of a function that no source file declares."), RequiresAnalysisApi {
        override fun visitCallExpression(expression: KtCallExpression) {
            analyze(expression) {
                val origin = expression.resolveToCall()?.successfulFunctionCallOrNull()?.symbol?.origin
                if (origin != null && origin != KaSymbolOrigin.SOURCE && origin != KaSymbolOrigin.JAVA_SOURCE) {
                    report(Finding(Entity.from(expression), expression.text + " is declared in " + origin))
                }
            }
            super.visitCallExpression(expression)
        }
    }
    """

private const val CALLER =
    "package app\n\nimport app.deep.Deep\nimport app.deep.deep\nimport lib.dependency\n\n" +
        "fun caller(): Int = sibling() + dependency() + deep() + Deep.member()\n"
private const val DEEP = "package app.deep\n\nfun deep(): Int = 3\n\nobject Deep {\n    fun member(): Int = 4\n}\n"
private const val SIBLING = "package app\n\nfun sibling(): Int = 1\n"
private const val DEPENDENCY = "package lib\n\nfun dependency(): Int = 2\n"

private fun compiled(work: Path, classes: Path, classpath: String, vararg files: Pair<String, String>): Path {
    val written =
        files.map { (name, content) ->
            work.resolve(name).also { it.parent.createDirectories() }.also { it.writeText(content.trimIndent()) }
        }
    val arguments =
        listOf("-d", classes.toString(), "-no-stdlib", "-cp", classpath, "-module-name", classes.fileName.toString()) +
            written.map { it.toString() }
    val exit = K2JVMCompiler().exec(System.err, *arguments.toTypedArray())
    check(exit == ExitCode.OK) { "kotlinc ended with $exit" }
    return classes
}

private val rules: Path by lazy {
    val classes = compiled(directory.resolve("rule"), directory.resolve("rules"), System.getProperty("java.class.path"), "Origins.kt" to RULE)
    classes.resolve("META-INF/services").createDirectories().resolve("dev.detekt.api.RuleSetProvider").writeText("planted.Origins\n")
    classes
}
private val config: Path by lazy {
    directory.resolve("detekt.yml").also { it.writeText("origins:\n  CallOutsideSources:\n    active: true\n") }
}
private val ownClasses: Path by lazy {
    compiled(
        directory.resolve("own-src"),
        directory.resolve("own"),
        stdlib,
        "app/Sibling.kt" to SIBLING,
        "app/deep/Deep.kt" to DEEP
    )
}
private val dependency: Path by lazy {
    compiled(directory.resolve("dep-src"), directory.resolve("dep"), stdlib, "lib/Dependency.kt" to DEPENDENCY)
}

private fun asked(content: String, own: List<DetektSource>, beside: List<DetektSource> = emptyList()): ToolRequest<DetektSettings> =
    ToolRequest(
        path = directory.resolve("src/main/kotlin/app/Caller.kt").toString(),
        content = content,
        checkout = directory.toString(),
        environment = "origins",
        limit = 4,
        settings =
        DetektSettings(
            full = true,
            errorsOnly = false,
            own = own,
            beside = beside,
            configs = listOf(config.toString()),
            buildUponDefaultConfig = true,
            plugins = listOf(rules.toString()),
            pluginsName = "origins",
            classpath = listOf(ownClasses.toString(), dependency.toString(), stdlib),
            friends = emptyList(),
            jvmTarget = "21",
            compiler = DetektCompiler.PLAIN,
            baseline = null,
        ),
    )

private fun told(reply: ToolReply): List<String> =
    reply.errors.map { "error ${it.kind} ${it.message}" } +
        reply.findings.filter { it.rule == "CallOutsideSources" }.map { "${it.line} ${it.message}" }

class SourceOriginTest {
    @Test
    fun `rules see a sibling file's function as source but not a function from another module`() {
        val beside = listOf(DetektSource("src/main/kotlin/app/Sibling.kt", SIBLING), DetektSource("src/main/kotlin/app/deep/Deep.kt", DEEP))
        DetektTool().use { tool ->
            val alone = tool.analyze(asked(CALLER, emptyList()))
            val together = tool.analyze(asked(CALLER, beside))

            assertThat(told(alone)).containsExactly(
                "7 sibling() is declared in LIBRARY",
                "7 dependency() is declared in LIBRARY",
                "7 deep() is declared in LIBRARY",
                "7 member() is declared in LIBRARY",
            )
            assertThat(told(together)).containsExactly("7 dependency() is declared in LIBRARY")
        }
    }
}
