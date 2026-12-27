package com.toasttab.entangler

import com.toasttab.entangler.engine.Analyzer
import com.toasttab.entangler.engine.Outcome
import com.toasttab.entangler.engine.Plan
import com.toasttab.entangler.engine.Target
import com.toasttab.entangler.engine.Verdict
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

internal class Keeping : Analyzer {
    private val open = ConcurrentHashMap.newKeySet<String>()
    val closed = ConcurrentLinkedQueue<String>()
    override val id = "keeping"

    override fun plan(target: Target): Plan {
        val module = target.relPath.substringBefore('/')
        return Plan.Run("fingerprint", Plan.Session("keeping:$module", module, listOf(module))) {
            open += module
            Verdict(Outcome.OK, emptyList())
        }
    }

    override fun release(environments: Collection<String>): Int {
        val closing = environments.filter(open::remove)
        closed += closing
        return closing.size
    }

    override fun kept(): String =
        "${open.size} sessions"
}
