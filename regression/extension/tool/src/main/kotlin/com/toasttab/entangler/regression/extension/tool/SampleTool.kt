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

package com.toasttab.entangler.regression.extension.tool

import com.toasttab.entangler.analyzer.api.tool.ToolFinding
import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolOutcome
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import com.toasttab.entangler.regression.extension.settings.SampleSettings
import java.time.Duration

/** A type defined only in the tool half's jar. */
interface Apart

/**
 * The sample extension's tool half. Its single finding reports which worker classes its class loader can load. It can
 * load the tool half interface and settings but can't load the analyzer interface.
 */
class SampleTool : ToolHalf<SampleSettings> {
    override fun analyze(request: ToolRequest<SampleSettings>): ToolReply {
        val own = Apart::class.java.classLoader !== ToolHalf::class.java.classLoader
        val worker = runCatching { Class.forName(WORKER_ONLY, false, Apart::class.java.classLoader) }.isSuccess
        val message = "the tool half ran for ${request.settings.project}, own loader $own, reaches the worker's analyzers $worker"
        return ToolReply(
            ToolOutcome.TOLD,
            null,
            listOf(ToolFinding("SampleTool", message, request.path, 1, 1, "error")),
            emptyList(),
            null,
            false
        )
    }

    override fun trim(idle: Duration): Int =
        0

    override fun release(environments: List<String>): Int =
        0

    override fun count(): Int =
        0
}

private const val WORKER_ONLY = "com.toasttab.entangler.analyzer.api.Analyzer"
