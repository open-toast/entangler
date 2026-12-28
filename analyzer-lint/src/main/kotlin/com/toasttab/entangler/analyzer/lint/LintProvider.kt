package com.toasttab.entangler.analyzer.lint

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.analyzer.api.Host

internal class LintProvider : AnalyzerProvider {
    override fun analyzers(host: Host): List<Analyzer> {
        System.setProperty("kotlin.environment.keepalive", "true")
        System.setProperty("android.lint.skip.bytecode.verifier", "true")
        return listOf(LintAnalyzer(host))
    }
}
