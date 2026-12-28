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

package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.api.SectionParser
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings

internal class DetektProvider : AnalyzerProvider {
    override val sections: List<SectionParser> = listOf(DetektSections)

    override fun analyzers(host: Host): List<Analyzer> {
        System.setProperty("kotlin.environment.keepalive", "true")
        val tools = host.tools.pool(DetektSettings::class.java)
        return listOf(DetektAnalyzer(true, host, tools), DetektAnalyzer(false, host, tools))
    }
}
