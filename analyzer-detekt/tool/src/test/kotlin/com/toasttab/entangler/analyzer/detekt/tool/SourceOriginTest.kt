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
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.analyzer.detekt.settings.DetektCompiler
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings
import com.toasttab.entangler.analyzer.detekt.settings.DetektSource
import com.toasttab.entangler.analyzer.shared.Leftovers
import com.toasttab.entangler.analyzer.shared.Superseded
import com.toasttab.entangler.analyzer.shared.telling
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.InstantSource
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.isRegularFile
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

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
private const val STEPPING = "package app\n\nfun stepping(): Int = stepped { it + 1 } + named { it + 2 }\n"
private const val STEPPED_COMPILED = "package app\n\ninternal fun <R> stepped(steps: (Int) -> R): R = steps(1)\n"
private const val STEPPED = "package app\n\ninternal fun <R> stepped(start: String = \"1\", steps: (Int) -> R): R = steps(start.toInt())\n"
private const val NAMED_COMPILED = "@file:JvmName(\"Steps\")\n\npackage app\n\nfun <R> named(steps: (Int) -> R): R = steps(1)\n"
private const val NAMED = "@file:JvmName(\"Steps\")\n\npackage app\n\nfun <R> named(start: Int = 1, steps: (Int) -> R): R = steps(start)\n"
private const val PART_HEADER = "@file:JvmName(\"Steps\")\n@file:JvmMultifileClass\n\npackage app\n\n"
private const val PART_COMPILED = PART_HEADER + "fun <R> named(steps: (Int) -> R): R = steps(1)\n"
private const val PART = PART_HEADER + "fun <R> named(start: Int = 1, steps: (Int) -> R): R = steps(start)\n"
private const val HOLDER_COMPILED = "package app\n\nclass Holder {\n    class Inner {\n        fun old(): Int = 1\n    }\n}\n"
private const val HOLDER = "package app\n\nclass Holder {\n    fun fresh(): Int = 2\n}\n"
private const val NESTING = "package app\n\nfun nesting(): Int = Holder.Inner().old()\n"
private const val OTHER = "package app\n\nfun other(): Int = stepped { it + 1 }\n"
private const val TITLED_COMPILED = "package lib\n\nclass Titled(val title: String) {\n    fun shown(): String = title\n}\n"
private const val TITLED = "package lib\n\nclass Titled(val title: String) {\n    fun shown(): Int = title.length\n}\n"
private const val TITLING = "package app\n\nimport lib.Titled\n\nfun titling(titled: Titled): String = titled.shown()\n"
private const val LABELLED_COMPILED = "package lib\n\nfun label(): String = \"a\"\n"
private const val LABELLED = "package lib\n\nfun label(prefix: String): String = prefix\n"
private const val LABELLING = "package app\n\nimport lib.label\n\nfun labelling(): String = label()\n"
private const val SEVERAL = "package lib\n\nfun plain(): Int = 1\n\nval held: Int = 2\n\nfun String.extended(): Int = 3\n"
private const val IMPORTING =
    "package app\n\nimport lib.extended\nimport lib.held\nimport lib.plain\n\nfun importing(): Int = plain() + held + \"\".extended()\n"
private const val QUALIFYING = "package app\n\nfun qualifying(): Int = lib.plain()\n"
private const val SELF_STEPPING = "$STEPPED\nfun stepping(): Int = stepped { it + 1 }\n"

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

private class CompiledOrigins(
    val directory: Path
) {
    val rules: Path by lazy {
        val classes =
            compiled(
                directory.resolve("rule"),
                directory.resolve("rules"),
                System.getProperty("java.class.path"),
                "Origins.kt" to RULE,
            )
        classes.resolve("META-INF/services").createDirectories().resolve("dev.detekt.api.RuleSetProvider").writeText("planted.Origins\n")
        classes
    }
    val config: Path by lazy {
        directory.resolve("detekt.yml").also { it.writeText("origins:\n  CallOutsideSources:\n    active: true\n") }
    }
    val ownClasses: Path by lazy {
        compiled(
            directory.resolve("own-src"),
            directory.resolve("own"),
            stdlib,
            "app/Sibling.kt" to SIBLING,
            "app/deep/Deep.kt" to DEEP
        )
    }
    val earlierClasses: Path by lazy {
        compiled(
            directory.resolve("earlier-src"),
            directory.resolve("earlier"),
            stdlib,
            "app/Stepped.kt" to STEPPED_COMPILED,
            "app/Named.kt" to NAMED_COMPILED
        )
    }
    val partClasses: Path by lazy {
        compiled(
            directory.resolve("part-src"),
            directory.resolve("part"),
            stdlib,
            "app/Stepped.kt" to STEPPED_COMPILED,
            "app/Named.kt" to PART_COMPILED
        )
    }
    val holderClasses: Path by lazy {
        compiled(directory.resolve("holder-src"), directory.resolve("holder"), stdlib, "app/Holder.kt" to HOLDER_COMPILED)
    }
    val earlierJar: Path by lazy {
        val jar = directory.resolve("earlier.jar")
        JarOutputStream(jar.outputStream()).use { out ->
            Files.walk(earlierClasses).use { files ->
                files.filter { it.isRegularFile() }.forEach { file ->
                    out.putNextEntry(JarEntry(earlierClasses.relativize(file).joinToString("/")))
                    out.write(file.readBytes())
                    out.closeEntry()
                }
            }
        }
        jar
    }
    val dependency: Path by lazy {
        compiled(directory.resolve("dep-src"), directory.resolve("dep"), stdlib, "lib/Dependency.kt" to DEPENDENCY)
    }

    val titledClasses: Path by lazy {
        compiled(directory.resolve("titled-src"), directory.resolve("titled"), stdlib, "lib/Titled.kt" to TITLED_COMPILED)
    }

    val labelledClasses: Path by lazy {
        compiled(directory.resolve("labelled-src"), directory.resolve("labelled"), stdlib, "lib/Labelled.kt" to LABELLED_COMPILED)
    }

    val severalClasses: Path by lazy {
        compiled(directory.resolve("several-src"), directory.resolve("several"), stdlib, "lib/Several.kt" to SEVERAL)
    }
}

private lateinit var compiled: CompiledOrigins

private fun asked(
    content: String,
    own: List<DetektSource>,
    beside: List<DetektSource> = emptyList(),
    classes: Path = compiled.ownClasses,
    name: String = "Caller.kt",
    environment: String = "origins",
): ToolRequest<DetektSettings> =
    ToolRequest(
        path = compiled.directory.resolve("src/main/kotlin/app/$name").toString(),
        content = content,
        checkout = compiled.directory.toString(),
        environment = environment,
        limit = 4,
        settings =
        DetektSettings(
            full = true,
            errorsOnly = false,
            own = own,
            beside = beside,
            configs = listOf(compiled.config.toString()),
            buildUponDefaultConfig = true,
            plugins = listOf(compiled.rules.toString()),
            pluginsName = "origins",
            classpath = listOf(classes.toString(), compiled.dependency.toString(), stdlib),
            friends = listOf(classes.toString()),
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

    @Test
    fun `rules see a task source function as source even if its compiled signature differs`() {
        val task = listOf(DetektSource("src/main/kotlin/app/Stepped.kt", STEPPED), DetektSource("src/main/kotlin/app/Named.kt", NAMED))
        DetektTool().use { tool ->
            val alone = tool.analyze(asked(STEPPING, emptyList(), classes = compiled.earlierClasses))
            val together = tool.analyze(asked(STEPPING, task, classes = compiled.earlierClasses))
            val again = tool.analyze(asked(STEPPING, task, classes = compiled.earlierClasses))

            assertThat(told(alone)).containsExactly("3 stepped { it + 1 } is declared in LIBRARY", "3 named { it + 2 } is declared in LIBRARY")
            assertThat(told(together)).isEmpty()
            assertThat(together.reused).isFalse()
            assertThat(told(again)).isEmpty()
            assertThat(again.reused).isTrue()
        }
    }

    @Test
    fun `rules see the task's source function even when a jar has a different compiled signature`() {
        val task = listOf(DetektSource("src/main/kotlin/app/Stepped.kt", STEPPED), DetektSource("src/main/kotlin/app/Named.kt", NAMED))
        DetektTool().use { tool ->
            val together = tool.analyze(asked(STEPPING, task, classes = compiled.earlierJar))
            val again = tool.analyze(asked(STEPPING, task, classes = compiled.earlierJar))

            assertThat(told(together)).isEmpty()
            assertThat(together.reused).isFalse()
            assertThat(told(again)).isEmpty()
            assertThat(again.reused).isTrue()
        }
    }

    @Test
    fun `rules see a sibling source function even when a class directory has a different compiled signature`() {
        val beside = listOf(DetektSource("src/main/kotlin/app/Stepped.kt", STEPPED), DetektSource("src/main/kotlin/app/Named.kt", NAMED))
        DetektTool().use { tool ->
            val together = tool.analyze(asked(STEPPING, emptyList(), beside, classes = compiled.earlierClasses))

            assertThat(told(together)).isEmpty()
            assertThat(together.outcome).isEqualTo(ToolOutcome.TOLD)
        }
    }

    @Test
    fun `rules see a multifile class function in source even when its compiled signature differs`() {
        val task = listOf(DetektSource("src/main/kotlin/app/Stepped.kt", STEPPED), DetektSource("src/main/kotlin/app/Named.kt", PART))
        DetektTool().use { tool ->
            val together = tool.analyze(asked(STEPPING, task, classes = compiled.partClasses))

            assertThat(told(together)).isEmpty()
            assertThat(together.outcome).isEqualTo(ToolOutcome.TOLD)
        }
    }

    @Test
    fun `hides a compiled copy only for files analyzed with its source as requests alternate`() {
        val beside = listOf(DetektSource("src/main/kotlin/app/Stepped.kt", STEPPED))
        DetektTool().use { tool ->
            val first = tool.analyze(asked(OTHER, emptyList(), beside, classes = compiled.earlierClasses, name = "Other.kt"))
            val without = tool.analyze(asked(OTHER, emptyList(), classes = compiled.earlierClasses, name = "Other.kt"))
            val again = tool.analyze(asked(OTHER, emptyList(), beside, classes = compiled.earlierClasses, name = "Other.kt"))

            assertThat(told(first)).isEmpty()
            assertThat(told(without)).containsExactly("3 stepped { it + 1 } is declared in LIBRARY")
            assertThat(without.reused).isFalse()
            assertThat(told(again)).isEmpty()
            assertThat(again.reused).isFalse()
        }
    }

    @Test
    fun `returns UNSURE and names the compiled copy if it overrides source and cannot be hidden`() {
        val beside = listOf(DetektSource("src/main/kotlin/app/Stepped.kt", STEPPED))
        val unseeing = { _: List<Any>, classpath: List<String> -> Superseded(listOf(Any()), classpath) }
        val blind = DetektTool(InstantSource.system(), Leftovers.KNOWN, printing(), telling(), {}, unseeing)

        val reply = blind.use { it.analyze(asked(OTHER, emptyList(), beside, classes = compiled.earlierClasses, name = "Other.kt")) }

        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNSURE)
        assertThat(reply.note)
            .isEqualTo(
                "the compiler read app/SteppedKt, a compiled copy of src/main/kotlin/app/Stepped.kt, in place of the file, " +
                    "and it could not be kept from the classpath"
            )
        assertThat(reply.findings).isEmpty()
        assertThat(reply.errors).isEmpty()
    }

    @Test
    fun `returns UNSURE and names the compiled copy if it overrides source in all three setup attempts`() {
        val beside = listOf(DetektSource("src/main/kotlin/app/Stepped.kt", STEPPED))
        var built = 0
        val showing = { _: List<Any>, classpath: List<String> ->
            built++
            Superseded(emptyList(), classpath)
        }

        val reply =
            DetektTool(InstantSource.system(), Leftovers.KNOWN, printing(), telling(), {}, showing).use {
                it.analyze(asked(OTHER, emptyList(), beside, classes = compiled.earlierClasses, name = "Other.kt"))
            }

        assertThat(reply.outcome).isEqualTo(ToolOutcome.UNSURE)
        assertThat(
            reply.note
        ).startsWith("the compiler read app/SteppedKt, a compiled copy of src/main/kotlin/app/Stepped.kt, in place of the file")
        assertThat(built).isEqualTo(3)
    }

    @Test
    fun `rules see the target file's function as source even if its compiled signature differs`() {
        DetektTool().use { tool ->
            val reply = tool.analyze(asked(SELF_STEPPING, emptyList(), classes = compiled.earlierClasses, name = "Stepped.kt"))

            assertThat(told(reply).filter { it.startsWith("5 ") }).isEmpty()
            assertThat(reply.errors).isEmpty()
        }
    }

    @Test
    fun `separates errors that occur with a dependency's source but disappear with its compiled copy`() {
        val changed = listOf(DetektSource("lib/src/main/kotlin/lib/Titled.kt", TITLED))
        val same = listOf(DetektSource("lib/src/main/kotlin/lib/Titled.kt", TITLED_COMPILED))
        DetektTool().use { tool ->
            val alone = tool.analyze(asked(TITLING, emptyList(), classes = compiled.titledClasses, name = "Titling.kt"))
            val together = tool.analyze(asked(TITLING, emptyList(), changed, compiled.titledClasses, "Titling.kt"))
            val agreeing = tool.analyze(asked(TITLING, emptyList(), same, compiled.titledClasses, "Titling.kt"))

            assertThat(alone.errors + alone.apart + together.errors + agreeing.errors + agreeing.apart).isEmpty()
            assertThat(together.apart.map { "${it.line}:${it.column} ${it.kind}" }).containsExactly("5:39 RETURN_TYPE_MISMATCH")
        }
    }

    @Test
    fun `separates errors caused by a changed source function when the compiled function still works`() {
        val changed = listOf(DetektSource("lib/src/main/kotlin/lib/Labelled.kt", LABELLED))
        DetektTool().use { tool ->
            val together = tool.analyze(asked(LABELLING, emptyList(), changed, compiled.labelledClasses, "Labelling.kt"))
            val again = tool.analyze(asked(LABELLING, emptyList(), changed, compiled.labelledClasses, "Labelling.kt"))

            assertThat(together.errors + again.errors).isEmpty()
            assertThat(together.apart.map { "${it.line}:${it.column} ${it.kind}" }).containsExactly("5:27 NO_VALUE_FOR_PARAMETER")
            assertThat(again.apart.map { it.kind }).containsExactly("NO_VALUE_FOR_PARAMETER")
            assertThat(told(together)).containsExactly("5 label() is declared in LIBRARY")
        }
    }

    @Test
    fun `reuses one setup with and without source when imported declarations match their compiled copies`() {
        var built = 0
        val counting = { libraries: List<Any>, classpath: List<String> ->
            built++
            Superseded(libraries, classpath)
        }
        val beside = listOf(DetektSource("lib/src/main/kotlin/lib/Several.kt", SEVERAL))
        val replies =
            DetektTool(InstantSource.system(), Leftovers.KNOWN, printing(), telling(), {}, counting).use { tool ->
                listOf(
                    tool.analyze(asked(IMPORTING, emptyList(), beside, compiled.severalClasses, "Importing.kt", "several")),
                    tool.analyze(asked(QUALIFYING, emptyList(), emptyList(), compiled.severalClasses, "Qualifying.kt", "several")),
                    tool.analyze(asked(IMPORTING, emptyList(), beside, compiled.severalClasses, "Importing.kt", "several")),
                )
            }

        assertThat(built).isEqualTo(1)
        assertThat(replies.map { it.reused }).containsExactly(false, true, true).inOrder()
        assertThat(replies.flatMap { it.errors + it.apart }).isEmpty()
        assertThat(
            replies.map(::told)
        ).containsExactly(emptyList<String>(), listOf("3 plain() is declared in LIBRARY"), emptyList<String>()).inOrder()
    }

    @Test
    fun `keeps the setup when no class directory contains a compiled copy of a task source`() {
        val added = listOf(DetektSource("src/main/kotlin/app/Added.kt", "package app\n\nfun added(): Int = 5\n"))
        DetektTool().use { tool ->
            val before = tool.analyze(asked(STEPPING, emptyList(), classes = compiled.earlierClasses))
            val after = tool.analyze(asked(STEPPING, added, classes = compiled.earlierClasses))

            assertThat(told(after)).isEqualTo(told(before))
            assertThat(after.reused).isTrue()
        }
    }

    @Test
    fun `a nested class removed from task source stays unresolved whether or not its compiled copy is hidden`() {
        val task = listOf(DetektSource("src/main/kotlin/app/Holder.kt", HOLDER))
        val unseeing = { _: List<Any>, classpath: List<String> -> Superseded(listOf(Any()), classpath) }
        val blind = DetektTool(InstantSource.system(), Leftovers.KNOWN, printing(), telling(), {}, unseeing)

        val unhidden =
            blind.use { it.analyze(asked(NESTING, task, classes = compiled.holderClasses, name = "Nesting.kt", environment = "blind")) }
        val hidden = DetektTool().use { it.analyze(asked(NESTING, task, classes = compiled.holderClasses, name = "Nesting.kt")) }

        assertThat(told(unhidden)).containsExactly("error UNRESOLVED_REFERENCE Unresolved reference 'Inner'.")
        assertThat(told(hidden)).containsExactly("error UNRESOLVED_REFERENCE Unresolved reference 'Inner'.")
        assertThat(listOf(unhidden.outcome, hidden.outcome)).containsExactly(ToolOutcome.TOLD, ToolOutcome.TOLD)
    }

    companion object {
        @JvmStatic
        @TempDir
        lateinit var shared: Path

        @JvmStatic
        @BeforeAll
        fun compile() {
            compiled = CompiledOrigins(shared)
        }
    }
}
