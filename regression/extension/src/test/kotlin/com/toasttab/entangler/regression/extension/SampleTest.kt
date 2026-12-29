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

package com.toasttab.entangler.regression.extension

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.Build
import com.toasttab.entangler.analyzer.api.Checkout
import com.toasttab.entangler.analyzer.api.FileFacts
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.ProjectWiring
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Synced
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.ToolHalves
import com.toasttab.entangler.analyzer.api.ToolPool
import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.regression.extension.settings.SampleSettings
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

private val ROOT = Path.of("/checkout")
private val TOOLS = Path.of("/installation/tools")
private val KOTLIN = TOOLS.resolve("kotlin-stdlib-2.jar")

private inline fun <reified T> unasked(): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error("${method.name} was asked") } as T

private class AnsweringTool :
    ToolPool<SampleSettings>,
    ToolHalf<SampleSettings> {
    val requests = mutableListOf<ToolRequest<SampleSettings>>()
    val classpaths = mutableListOf<List<Path>>()

    override fun <T> ask(user: String, name: String, classpath: List<Path>, call: (ToolHalf<SampleSettings>) -> T): T {
        classpaths += classpath
        return call(this)
    }

    override fun <T : Any> askCreated(user: String, call: (ToolHalf<SampleSettings>) -> T): List<T> =
        emptyList()

    override fun analyze(request: ToolRequest<SampleSettings>): ToolReply {
        requests += request
        val said = ToolFinding("SampleTool", "the tool half ran for ${request.settings.project}", request.path, 2, 3, "error")
        return ToolReply(ToolOutcome.TOLD, null, listOf(said), emptyList(), null, false)
    }

    override fun trim(idle: Duration): Int =
        0

    override fun release(environments: List<String>): Int =
        0

    override fun count(): Int =
        0
}

private class SampleHost(
    owner: ProjectWiring?,
    tool: AnsweringTool
) : Host by unasked() {
    override val files =
        object : FileFacts by unasked() {
            override fun jars(directory: Path): List<Path> =
                if (directory == TOOLS) listOf(KOTLIN, TOOLS.resolve("slf4j-api-2.jar")) else listOf(directory.resolve("sample-tool.jar"))

            override fun stamp(files: List<Path?>): String =
                files.joinToString(",") { it?.fileName.toString() }
        }

    override val build =
        object : Build by unasked() {
            override fun wiring(checkout: Checkout): Synced =
                object : Synced by unasked() {
                    override fun owner(relPath: String): ProjectWiring? =
                        owner
                }
        }

    override val tools =
        object : ToolHalves {
            override val directory = TOOLS

            @Suppress("UNCHECKED_CAST")
            override fun <S : Any> pool(settings: Class<S>): ToolPool<S> =
                tool as ToolPool<S>
        }
}

private val SHARING =
    object : Sharing by unasked() {
        override fun text(text: String): String =
            text
    }

private fun project(path: String, section: String?): ProjectWiring =
    ProjectWiring(
        build = "",
        path = path,
        dir = path.trim(':'),
        script = null,
        scriptHash = "",
        sets = null,
        synced = Instant.EPOCH,
        included = emptyList(),
        compile = null,
        sections = section?.let { mapOf("sample" to SampleSections.project(Json.decodeFromString(it), SHARING)) }.orEmpty(),
        offers = emptyList(),
        classes = emptyList(),
        tasks = emptyMap(),
        umbrellas = emptySet(),
        compiles = emptyList(),
        generates = emptyList(),
    )

private fun target(relPath: String): Target =
    Target(
        object : Checkout {
            override val root = ROOT
        },
        relPath,
        "anything\n"
    )

private fun sample(owner: ProjectWiring?, tool: AnsweringTool): Analyzer =
    SampleProvider().analyzers(SampleHost(owner, tool)).single()

class SampleTest {
    @Test
    fun `sample findings include project settings, tool output and whether the worker can load tool classes`() {
        val tool = AnsweringTool()
        val plan = sample(project(":app", """{"path": ":app", "checked": true}"""), tool).plan(target("app/notes/a.sample")) as Plan.Run

        val verdict = plan.body()

        assertThat(verdict.outcome).isEqualTo(Outcome.OK)
        assertThat(verdict.findings.map { "${it.analyzer} ${it.rule} ${it.line}:${it.column} ${it.message}" })
            .containsExactly(
                "sample SampleRule 1:1 a sample finding in :app, whose build has sampleCheck: true",
                "sample SampleTool 2:3 the tool half ran for :app",
                "sample SampleWorker 1:1 the worker reaches the tool half's classes false",
            )
            .inOrder()
        assertThat(tool.requests.map { "${it.path} ${it.checkout} ${it.content}" }).containsExactly("app/notes/a.sample /checkout anything\n")
    }

    @Test
    fun `loads sibling jars and Kotlin stdlib for the tool and fingerprints them with the project section`() {
        val tool = AnsweringTool()
        val checked = sample(project(":app", """{"path": ":app", "checked": true}"""), tool).plan(target("app/a.sample")) as Plan.Run
        val unchecked = sample(project(":app", """{"path": ":app"}"""), tool).plan(target("app/a.sample")) as Plan.Run

        val verdict = checked.body()

        assertThat(verdict.findings).hasSize(3)
        assertThat(tool.classpaths.single().map { it.fileName.toString() }).containsExactly("sample-tool.jar", "kotlin-stdlib-2.jar").inOrder()
        assertThat(checked.fingerprint).isEqualTo("sample|:app|true|sample-tool.jar,kotlin-stdlib-2.jar")
        assertThat(unchecked.fingerprint).isEqualTo("sample|:app|false|sample-tool.jar,kotlin-stdlib-2.jar")
    }

    @Test
    fun `ignores non-sample files and skips samples as unsynced if the project lacks a sample section`() {
        val tool = AnsweringTool()

        val other = sample(project(":app", """{"path": ":app"}"""), tool).plan(target("app/src/main/kotlin/A.kt"))
        val unsynced = sample(project(":app", null), tool).plan(target("app/a.sample")) as Plan.Skip
        val unowned = sample(null, tool).plan(target("a.sample")) as Plan.Skip

        assertThat(other).isEqualTo(Plan.NotApplicable)
        assertThat(listOf(unsynced, unowned).map { it.code }).containsExactly("unsynced", "unsynced")
        assertThat(unsynced.reason).isEqualTo("no sync has reported the sample section of this file's project")
        assertThat(tool.requests).isEmpty()
    }

    @Test
    fun `provider registers the sample section parser and sample sections share no data`() {
        val parser = SampleProvider().sections.single()

        assertThat(parser.id).isEqualTo("sample")
        assertThat(parser.names(Json.decodeFromString("""{"path": ":app", "checked": true}"""))).isEmpty()
        assertThat(parser.shared(Json.decodeFromString("""{"id": "a"}""")).toString()).isEqualTo("""{"id":"a"}""")
    }
}
