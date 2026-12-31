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

import java.io.File
import java.lang.instrument.Instrumentation
import java.nio.file.Path
import java.util.jar.JarFile

/** The agent entry point the JVM calls before the main class when started with `-javaagent:<this jar>[=<record file>]`. */
object Agent {
    /**
     * Registers the rewrites in [knownGradle] with [instrumentation] only if this JVM runs a Gradle daemon whose version is
     * listed and the distribution contains the exact classes the rewrites expect. After registration, sets the system property
     * [MARKER] to [REVISION] for builds in the daemon to read. Otherwise the agent stays inactive, prints nothing and sets no
     * properties.
     *
     * [arguments] is the path to a log file with one line per action the agent takes or skips. Pass null to disable logging.
     * Never throws.
     */
    @JvmStatic
    fun premain(arguments: String?, instrumentation: Instrumentation) {
        val started = Started(System.getProperty("sun.java.command"), System.getProperty("java.class.path"))
        install(started, knownGradle, Record(arguments, ProcessHandle.current().pid()), instrumentation, System::setProperty)
    }
}

internal class Started(
    val command: String?,
    val classPath: String?
)

internal fun install(
    started: Started,
    known: Map<String?, Map<String, Patch>>,
    record: Record,
    instrumentation: Instrumentation,
    mark: (String, String) -> Unit,
) {
    try {
        val version = daemonVersion(started.command)
        val patches = known[version]
        val refused = if (version == null || patches == null) null else refused(version, patches, plugins(started.classPath))
        if (version == null) {
            record.note("inactive: this JVM is not a Gradle daemon")
        } else if (patches == null) {
            record.note("inactive: Gradle $version is not a version this agent knows")
        } else if (refused != null) {
            record.note("inactive: $refused")
        } else {
            instrumentation.addTransformer(GradleTransformer(patches, record))
            mark(MARKER, REVISION)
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

private fun plugins(classPath: String?): Path? =
    classPath
        ?.split(File.pathSeparator)
        ?.firstOrNull { File(it).name.startsWith(DAEMON_JAR) }
        ?.let { File(it).absoluteFile.parentFile.toPath().resolve("plugins") }

private fun refused(version: String, patches: Map<String, Patch>, plugins: Path?): String? {
    if (plugins == null) {
        return "the daemon's class path names no Gradle distribution"
    }
    return patches.entries.firstNotNullOfOrNull { (name, patch) ->
        val jar = plugins.resolve("${patch.module}-$version.jar").normalize()
        val bytes = JarFile(jar.toFile()).use { held -> held.getEntry("$name.class")?.let { held.getInputStream(it).readBytes() } }
        val found = bytes?.let(::sha256)
        when {
            bytes == null -> "$jar holds no $name"
            found != patch.sha256 -> "the bytes of $name are $found, not the known ${patch.sha256}"
            else -> null.also { rewritten(patch, bytes) }
        }
    }
}

internal const val MARKER = "entangler.gradle.agent"

/**
 * Bump this whenever the rewrites change. Clients rely on [MARKER] to detect daemons still running an older agent.
 */
internal const val REVISION = "2"

private const val DAEMON = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"
private const val DAEMON_JAR = "gradle-daemon-main"
