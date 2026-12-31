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

    @Volatile
    var closedOn: Thread? = null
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
        closedOn = Thread.currentThread()
    }
}

class Unclosable :
    ToolHalf<ProbeSettings>,
    AutoCloseable {
    @Volatile
    var attempts = 0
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
        attempts++
        error("cannot be closed")
    }
}
