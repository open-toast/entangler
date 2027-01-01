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

package com.toasttab.entangler

import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.Threads
import java.time.Duration
import java.util.concurrent.ThreadLocalRandom

private const val KEYS = 1_024
private const val SESSIONS = 10
private val MINUTE = Duration.ofMinutes(1)

@State(Scope.Benchmark)
class FreshBenchmark {
    private val fresh = Fresh<String, String>(Spans(), MINUTE)
    private val keys = List(KEYS) { "module-$it/src/main/kotlin" }
    private var next = 0

    @Setup
    fun fill() {
        keys.forEach { key -> fresh.get(key) { it } }
    }

    @Benchmark
    fun hit(): String =
        fresh.get(keys[next++ % KEYS]) { it }

    @Benchmark
    @Threads(SESSIONS)
    fun hitTenThreads(): String =
        fresh.get(keys[ThreadLocalRandom.current().nextInt(KEYS)]) { it }
}
