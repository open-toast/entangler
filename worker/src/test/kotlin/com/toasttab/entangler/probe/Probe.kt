package com.toasttab.entangler.probe

import com.toasttab.entangler.analyzer.api.tool.ToolHalf
import com.toasttab.entangler.analyzer.api.tool.ToolReply
import com.toasttab.entangler.analyzer.api.tool.ToolRequest
import java.time.Duration

class ProbeSettings

class Probe :
    ToolHalf<ProbeSettings>,
    AutoCloseable {
    @Volatile
    var closed = false
        private set

    override fun analyze(request: ToolRequest<ProbeSettings>): ToolReply =
        error("nothing to analyze")

    override fun trim(idle: Duration): Int =
        0

    override fun release(environments: List<String>): Int =
        0

    override fun count(): Int =
        0

    override fun close() {
        closed = true
    }
}
