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
import com.toasttab.entangler.client.Ran
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText

private val SAMPLE =
    """
    Analysis of sampling java (pid 4242) every 1 millisecond
    Call graph:
        100 Thread_1   DispatchQueue_1: com.apple.main-thread  (serial)
        + 100 start  (in dyld) + 6652  [0x192248f90]
        +   100 mach_msg_overwrite  (in libsystem_kernel.dylib) + 480  [0x1922e1a28]
        100 Thread_2: Java: ForkJoinPool-1-worker-1
        + 100 thread_start  (in libsystem_pthread.dylib) + 8  [0x1]
        +   60 ???  (in <unknown binary>)  [0x11b2a0314]
        +   ! 10 read  (in libsystem_kernel.dylib) + 8  [0x2]
        +   30 JavaThread::run()  (in libjvm.dylib) + 100  [0x3]
        +   10 __psynch_cvwait  (in libsystem_kernel.dylib) + 8  [0x4]
        100 Thread_3: Java: GC Thread#0
        + 100 thread_start  (in libsystem_pthread.dylib) + 8  [0x1]
        +   25 G1ParTask::work()  (in libjvm.dylib) + 4  [0x5]
        +   75 __psynch_cvwait  (in libsystem_kernel.dylib) + 8  [0x4]

    Total number in stack (recursive counted multiple, when >=5):
            5       thread_start  (in libsystem_pthread.dylib) + 0  [0x1]
    """.trimIndent()

private val REPORT =
    """
    | Threads | Cores in use |
    |---|---|
    | virtual threads | 0.90 |
    | GC pauses | 0.25 |
    | all | 1.15 |

    | Virtual threads were in | Share |
    |---|---|
    | compiled Java code | 55.6% |
    | libjvm.dylib | 33.3% |
    | system call read | 11.1% |

    read, 11.1%: thread_start
    """.trimIndent()

private fun FakeWorker.sampling(): FakeWorker {
    runs = { command ->
        if (command.first() == "sample") {
            Path.of(command.last()).writeText(SAMPLE)
        }
        Ran(0, "", "")
    }
    return this
}

class ThreadsTest {
    @TempDir
    lateinit var temporary: Path

    private fun fake(): FakeWorker =
        FakeWorker(temporary.toRealPath().resolve("bench").createDirectories())

    @Test
    fun `counts self samples by thread type and skips waiting frames`() {
        assertThat(threadsReport(SAMPLE.lines())).containsExactlyElementsIn(REPORT.lines()).inOrder()
    }

    @Test
    fun `rejects listings without a call graph`() {
        assertThrows<IllegalArgumentException> { threadsReport(listOf("Analysis of sampling java")) }
    }

    @Test
    fun `samples the worker for the requested duration in the given file`() {
        val fake = fake().sampling()
        val kept = fake.home.resolve("kept.txt")

        val result = Threads(fake.client).test(listOf("--seconds", "2", "--keep", kept.toString()))

        assertThat(result.stdout).isEqualTo(REPORT + "\n")
        assertThat(fake.ran).containsExactly(listOf("sample", "4242", "2", "1", "-file", kept.toString()))
        assertThat(kept.exists()).isTrue()
    }

    @Test
    fun `samples for 5 seconds and deletes the temporary file unless the sample is kept`() {
        val fake = fake().sampling()

        val result = Threads(fake.client).test(emptyList<String>())

        assertThat(result.stdout).isEqualTo(REPORT + "\n")
        assertThat(fake.ran.single().take(5)).containsExactly("sample", "4242", "5", "1", "-file").inOrder()
        assertThat(fake.ran.single().last()).endsWith("/sample.txt")
        assertThat(Path.of(fake.ran.single().last()).parent.exists()).isFalse()
    }
}
