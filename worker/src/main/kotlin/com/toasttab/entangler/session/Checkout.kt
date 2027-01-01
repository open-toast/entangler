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

package com.toasttab.entangler.session

import com.toasttab.entangler.workspace.Differing
import com.toasttab.entangler.workspace.Survey
import com.toasttab.entangler.workspace.Worktree
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture

internal class Checkout(
    val worktree: Worktree,
    val entered: Instant
) {
    var differed: CompletableFuture<Differing?> = CompletableFuture.completedFuture(null)

    var commit: String? = null

    val seen = mutableMapOf<String, FileTime>()

    var survey: CompletableFuture<Survey?>? = null

    var taken: CompletableFuture<Unit>? = null

    var looked = false

    var more = false

    var unanswered = false

    var saidUnanswered = false

    private var lost = false

    var partial = false

    /**
     * Call once per [survey] before updating [saidUnanswered]. The previous value determines whether the session still
     * needs to hear about an earlier Git failure.
     */
    fun untold(survey: Survey?): Boolean {
        lost = survey?.lost == true || (lost && !saidUnanswered)
        return lost
    }

    var lookStarted: Duration = Duration.ZERO

    var rewritten = false

    var commander: String? = null

    var commandEnded: Duration? = null
}

internal class Shells {
    private class Span(
        val start: Instant,
        var end: Instant?
    )

    private val spans = ArrayDeque<Span>()
    private var open = 0

    @Synchronized
    fun began(at: Instant) {
        if (open == 0) {
            spans += Span(at, null)
            if (spans.size > MAX_SPANS) {
                val first = spans.removeFirst()
                val second = spans.removeFirst()
                spans.addFirst(Span(first.start, second.end))
            }
        }
        open++
    }

    @Synchronized
    fun ended(at: Instant) {
        open = maxOf(open - 1, 0)
        if (open == 0) {
            spans.lastOrNull()?.end = at
        }
    }

    @Synchronized
    fun rested(at: Instant) {
        if (open > 0) {
            open = 0
            spans.lastOrNull()?.end = at
        }
    }

    @Synchronized
    fun covers(at: Instant): Boolean =
        spans.any { it.start <= at && it.end?.let { end -> at <= end } != false }
}

private const val MAX_SPANS = 64
