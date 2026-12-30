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

package com.toasttab.entangler.gradleagent

import java.lang.instrument.Instrumentation

/** The agent entry point the JVM calls before the main class when started with `-javaagent:<this jar>[=<record file>]`. */
object Agent {
    /**
     * Registers the rewrites in [knownGradle] with [instrumentation] only if this JVM runs a Gradle daemon whose version is
     * listed. Otherwise the agent stays inactive.
     *
     * [arguments] is the path to a log file with one line per action the agent takes or skips. Pass null to disable logging.
     * Never throws.
     */
    @JvmStatic
    fun premain(arguments: String?, instrumentation: Instrumentation) {
        install(System.getProperty("sun.java.command"), Record(arguments, ProcessHandle.current().pid()), instrumentation)
    }
}

internal fun install(command: String?, record: Record, instrumentation: Instrumentation) {
    try {
        val version = daemonVersion(command)
        val patches = knownGradle[version]
        if (version == null) {
            record.note("inactive: this JVM is not a Gradle daemon")
        } else if (patches == null) {
            record.note("inactive: Gradle $version is not a version this agent knows")
        } else {
            instrumentation.addTransformer(GradleTransformer(patches, record))
            record.note("active: Gradle $version")
        }
    } catch (failure: Throwable) {
        record.note("inactive: $failure")
    }
}

internal fun daemonVersion(command: String?): String? =
    command
        ?.split(' ')
        ?.takeIf { it.size == 2 && it.first() == DAEMON }
        ?.last()

private const val DAEMON = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"
