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

package com.toasttab.entangler.analyzer.shared

import com.intellij.util.concurrency.AppExecutorUtil
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

internal object PlatformEnd {
    private val open = AtomicInteger()

    fun opened() {
        open.incrementAndGet()
    }

    /**
     * Wait for all calls to this tool half to finish and dispose of its resources before calling this. The last close can shut
     * down the shared scheduler.
     */
    fun closed() {
        val loader = PlatformEnd::class.java.classLoader
        if (open.decrementAndGet() > 0 || loader === ClassLoader.getSystemClassLoader()) {
            return
        }
        val caller = Thread.currentThread()
        val started =
            Thread.getAllStackTraces().keys.filter {
                it !== caller && (it.contextClassLoader === loader || it.javaClass.classLoader === loader)
            }
        end(AppExecutorUtil.getAppScheduledExecutorService(), started, ENDING)?.let {
            System.err.println("entangler: a closed tool's classes stay loaded: $it")
        }
    }

    fun end(scheduler: Any, started: List<Thread>, limit: Duration): String? {
        val shutdown = scheduler.javaClass.declaredMethods.firstOrNull { it.name == SHUTDOWN && it.parameterCount == 0 }
        val unable =
            if (shutdown == null) {
                "no $SHUTDOWN in ${scheduler.javaClass.name}"
            } else {
                runCatching { shutdown.apply { isAccessible = true }.invoke(scheduler) }.exceptionOrNull()?.let { "${it.cause ?: it}" }
            }
        if (unable != null) {
            started.forEach(Thread::interrupt)
        }
        val ended = Thread.ofVirtual().start { started.forEach(Thread::join) }
        ended.join(limit)
        val running = started.filter(Thread::isAlive).joinToString(", ") { it.name }
        val left = listOfNotNull(unable, running.takeIf { it.isNotEmpty() }?.let { "its threads still run: $it" })
        return left.takeIf { it.isNotEmpty() }?.joinToString(", and ")
    }
}

private const val SHUTDOWN = "shutdownAppScheduledExecutorService"
private val ENDING = Duration.ofSeconds(5)
