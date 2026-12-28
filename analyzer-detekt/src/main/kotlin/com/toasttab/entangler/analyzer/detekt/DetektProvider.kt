package com.toasttab.entangler.analyzer.detekt

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.analyzer.api.Host
import com.toasttab.entangler.analyzer.detekt.settings.DetektSettings

internal class DetektProvider : AnalyzerProvider {
    override fun analyzers(host: Host): List<Analyzer> {
        System.setProperty("kotlin.environment.keepalive", "true")
        val tools = host.tools.pool(DetektSettings::class.java)
        return listOf(DetektAnalyzer(true, host, tools), DetektAnalyzer(false, host, tools))
    }
}
