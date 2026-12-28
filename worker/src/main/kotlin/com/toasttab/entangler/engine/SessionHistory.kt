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

package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import java.time.Duration
import java.time.Instant
import java.time.InstantSource

internal class SessionHistory(
    private val idle: Duration,
    private val clock: InstantSource
) {
    private val used = Caffeine.newBuilder().maximumSize(REMEMBERED).build<String, Instant>().asMap()
    private val serving = Caffeine.newBuilder().maximumSize(REMEMBERED).build<String, String>().asMap()

    fun note(session: String, purpose: String, built: Boolean): String? {
        val time = clock.instant()
        val last = used.put(session, time)
        val before = serving.put(purpose, session)
        if (!built) {
            return null
        }
        return when {
            last != null && Duration.between(last, time) >= idle -> "closed idle"
            last != null -> "evicted"
            before != null && before != session -> "inputs changed"
            else -> "first use"
        }
    }
}

private const val REMEMBERED = 10_000L
