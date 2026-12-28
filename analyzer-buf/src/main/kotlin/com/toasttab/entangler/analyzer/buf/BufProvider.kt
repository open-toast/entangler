package com.toasttab.entangler.analyzer.buf

import com.toasttab.entangler.analyzer.api.Analyzer
import com.toasttab.entangler.analyzer.api.AnalyzerProvider
import com.toasttab.entangler.analyzer.api.Host

internal class BufProvider : AnalyzerProvider {
    override fun analyzers(host: Host): List<Analyzer> =
        listOf(BufAnalyzer(host))
}
