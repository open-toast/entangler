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

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.analyzer.api.Finding
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.Outcome
import com.toasttab.entangler.analyzer.api.Plan
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.api.Sharing
import com.toasttab.entangler.analyzer.api.Target
import com.toasttab.entangler.analyzer.api.Verdict
import com.toasttab.entangler.analyzer.api.bool
import com.toasttab.entangler.analyzer.api.str
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.regression.extension.settings.SampleSettings
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import kotlin.io.path.name

/**
 * The analyzer provider installed by the `extension` regression command. Its analyzer checks `.sample` files, parses the
 * sections its reader reports during sync and runs its tool half in a separate class loader.
 */
class SampleProvider : AnalyzerProvider {
    override val sections: List<SectionParser> = listOf(SampleSections)

    override fun analyzers(host: Host): List<Analyzer> =
        listOf(Sample(host))
}

internal class SampleWiring(
    val path: String,
    val checked: Boolean
)

internal object SampleSections : SectionParser {
    override val id: String = "sample"

    @Suppress("NoRawJson")
    override fun project(section: JsonObject, sharing: Sharing): SampleWiring =
        SampleWiring(sharing.text(section.str("path").orEmpty()), section.bool("checked"))
}

internal class Sample(
    private val host: Host
) : Analyzer {
    override val id: String = "sample"
    private val tools = host.tools.pool(SampleSettings::class.java)
    private val beside = Path.of(Sample::class.java.protectionDomain.codeSource.location.toURI()).resolveSibling(TOOL_DIRECTORY)

    override fun plan(target: Target): Plan {
        if (!target.relPath.endsWith(".sample")) {
            return Plan.NotApplicable
        }
        val wiring =
            host.build.wiring(target.checkout).owner(target.relPath)?.section(id) as SampleWiring?
                ?: return Plan.Skip("unsynced", "no sync has reported the sample section of this file's project")
        val classpath = host.files.jars(beside) + host.files.jars(host.tools.directory).filter { it.name.startsWith(KOTLIN_LIBRARY) }
        return Plan.Run("sample|${wiring.path}|${wiring.checked}|${host.files.stamp(classpath)}", null) { run(target, wiring, classpath) }
    }

    private fun run(target: Target, wiring: SampleWiring, classpath: List<Path>): Verdict {
        val request = ToolRequest(target.relPath, target.content, target.checkout.root.toString(), "", 0, SampleSettings(wiring.path))
        val reply = tools.ask(id, host.files.stamp(classpath), classpath) { it.analyze(request) }
        val reached = runCatching { Class.forName(TOOL_ONLY) }.isSuccess
        return Verdict(
            Outcome.OK,
            listOf(Finding(id, "SampleRule", "a sample finding in ${wiring.path}, whose build has sampleCheck: ${wiring.checked}", 1, 1)) +
                reply.findings.map { Finding(id, it.rule, it.message, it.line, it.column) } +
                Finding(id, "SampleWorker", "the worker reaches the tool half's classes $reached", 1, 1),
        )
    }
}

private const val TOOL_DIRECTORY = "sample-tool"
private const val KOTLIN_LIBRARY = "kotlin-stdlib"
private const val TOOL_ONLY = "com.toasttab.entangler.regression.extension.tool.Apart"
