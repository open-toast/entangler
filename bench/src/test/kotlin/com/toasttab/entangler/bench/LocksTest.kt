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

package com.toasttab.entangler.bench

import com.github.ajalt.clikt.testing.test
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

private val WAITING =
    """
    jdk.JavaMonitorEnter {
      duration = 11.7 ms
      monitorClass = com.example.Store (classLoader = app)
      eventThread = "analysis-1" (javaThreadId = 2855)
      stackTrace = [
        java.lang.Object.wait() line: 1
        com.example.Store.read() line: 531
      ]
    }

    jdk.ThreadPark {
      duration = 1.5 s
      parkedClass = java.util.concurrent.locks.ReentrantLock${'$'}NonfairSync (classLoader = bootstrap)
      eventThread = "analysis-1" (javaThreadId = 2855)
      stackTrace = [
        jdk.internal.misc.Unsafe.park(boolean, long)
        com.example.Cache.clean() line: 3
      ]
    }

    jdk.ThreadPark {
      duration = 0.5 s
      parkedClass = java.util.concurrent.locks.ReentrantLock${'$'}NonfairSync (classLoader = bootstrap)
      eventThread = "analysis-2" (javaThreadId = 2856)
      stackTrace = [
        com.example.Cache.clean() line: 3
      ]
    }

    jdk.ThreadPark {
      duration = 2 m 3 s
      parkedClass = java.util.concurrent.ForkJoinPool (classLoader = bootstrap)
      eventThread = "analysis-2" (javaThreadId = 2856)
      stackTrace = [
        jdk.internal.misc.Unsafe.park(boolean, long)
        java.util.concurrent.ForkJoinPool.awaitWork() line: 3
      ]
    }

    jdk.JavaMonitorEnter {
      duration = 1.0 ms
      eventThread = "analysis-2" (javaThreadId = 2856)
      stackTrace = [
        java.lang.Object.wait() line: 1
      ]
    }

    jdk.ThreadPark {
      duration = 5.0 ms
      eventThread = "other" (javaThreadId = 1)
      stackTrace = [
        com.example.Other.wait() line: 3
      ]
    }

    jdk.ThreadPark {
      eventThread = "analysis-1" (javaThreadId = 2855)
    }
    """.trimIndent()

private val REPORT =
    """
    | Waiting in | Waits | Total ms | Longest ms |
    |---|---|---|---|
    | monitor, all | 2 | 12.7 | 11.70 |
    | park, all | 2 | 2000.0 | 1500.00 |
    | park with no frame outside the JDK (waiting for work) | 1 | 123000.0 | 123000.00 |

    | Kind | Waited on | Innermost frame outside the JDK | Waits | Total ms | Longest ms |
    |---|---|---|---|---|---|
    | park | java.util.concurrent.locks.ReentrantLock${'$'}NonfairSync | com.example.Cache.clean | 2 | 2000.0 | 1500.00 |
    | monitor | com.example.Store | com.example.Store.read | 1 | 11.7 | 11.70 |
    | monitor | ? | ? | 1 | 1.0 | 1.00 |
    """.trimIndent()

private fun waits(): Sequence<JfrEvent> =
    events(WAITING.lineSequence(), listOf("jdk.JavaMonitorEnter", "jdk.ThreadPark"))

class LocksTest {
    @Test
    fun `sums duration components in milliseconds`() {
        assertThat(millis("11.7 ms")).isEqualTo(11.7)
        assertThat(millis("1.5 s")).isEqualTo(1500.0)
        assertThat(millis("2 m 3 s")).isEqualTo(123_000.0)
        assertThat(millis("1,234.5 ms")).isEqualTo(1234.5)
        assertThat(millis("1 h")).isEqualTo(3_600_000.0)
        assertThat(millis("2 d")).isEqualTo(172_800_000.0)
        assertThat(millis("soon")).isEqualTo(0.0)
    }

    @Test
    fun `tracks total and longest wait times`() {
        assertThat(Waits().and(2.0).and(5.0).and(1.0)).isEqualTo(Waits(3, 8.0, 5.0))
    }

    @Test
    fun `assigns waits to the innermost non-JDK frame and counts parks without one as idle`() {
        assertThat(locksReport(waits(), Regex("analysis-.*"), 25)).containsExactlyElementsIn(REPORT.lines()).inOrder()
    }

    @Test
    fun `limits wait sites and matches only full thread names`() {
        assertThat(locksReport(waits(), Regex("analysis-.*"), 1)).containsExactlyElementsIn(REPORT.lines().dropLast(2)).inOrder()
        assertThat(locksReport(waits(), Regex("other"), 25).last()).isEqualTo("| park | ? | com.example.Other.wait | 1 | 5.0 | 5.00 |")
        assertThat(locksReport(waits(), Regex("analysis"), 25)).hasSize(8)
    }

    @Test
    fun `reads the listing and takes the row limit as the second argument`() {
        assertThat(Locks { WAITING.lineSequence() }.test(listOf("analysis-.*")).stdout).isEqualTo(REPORT + "\n")
        assertThat(
            Locks {
                WAITING.lineSequence()
            }.test(listOf("analysis-.*", "2")).stdout
        ).isEqualTo(REPORT.lines().dropLast(1).joinToString("\n", postfix = "\n"))
        assertThat(Locks { emptySequence() }.test(listOf("x", "many")).statusCode).isEqualTo(1)
    }
}
