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

package com.toasttab.entangler.analyzer.buf

import com.toasttab.entangler.analyzer.api.Patterns
import com.toasttab.entangler.analyzer.api.Reported
import com.toasttab.entangler.analyzer.api.StandIn
import com.toasttab.entangler.analyzer.api.Tooling
import com.toasttab.entangler.analyzer.api.Tree
import com.toasttab.entangler.analyzer.api.Unread
import com.toasttab.entangler.analyzer.api.Versioned
import com.toasttab.entangler.analyzer.api.fetched

internal object BufStandIn : StandIn {
    override fun unread(reported: Reported): Unread {
        val wired = reported.projects.mapNotNull { it.buf }
        return Unread(
            Unread.files(
                wired.mapNotNull { buf ->
                    buf.config?.takeIf { !it.startsWith('/') }
                }
            ) + wired.map { Tree(it.dir, SETTINGS) }
        )
    }
}

internal object BufTooling : Tooling {
    override fun versions(reported: Reported): List<Versioned> =
        reported.projects.mapNotNull { it.buf?.exe }.mapNotNull { fetched(BUF, it) }
}

private val SETTINGS = Patterns(BUF_SETTINGS.map { "**/$it" }, emptyList())
