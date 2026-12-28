package com.toasttab.entangler.engine

import com.toasttab.entangler.analyzer.api.Verdict
import java.time.Duration

internal class Analysis(
    val verdict: Verdict,
    val took: Duration,
    val cached: Boolean
) {
    val cold = verdict.cold && !cached

    fun asCached(): Analysis =
        Analysis(verdict, took, true)
}
