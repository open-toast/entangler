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

package com.toasttab.entangler.client

import java.nio.file.Path
import kotlin.io.path.isExecutable

/**
 * An entangler installation from a source checkout or a distribution. The launcher is under [home]. The worker writes
 * its files elsewhere.
 *
 * @property socket the worker's socket
 * @property events the worker's event log
 * @property port the port where the worker receives HTTP hooks
 */
class Installation(
    val home: Path,
    val socket: Path,
    val events: Path,
    val port: Int
) {
    /** The script for starting, stopping and querying this installation's worker. */
    val launcher: Path = home.resolve(LAUNCHER)

    companion object {
        /** Returns the installation at [home] after asking its launcher for the worker's port, socket path and log directory. */
        fun at(home: Path): Installation {
            val asking = listOf(home.resolve(LAUNCHER).toString(), "where")
            val said = run(asking).orFail(asking).lineSequence().associate { it.substringBefore(' ') to it.substringAfter(' ', "") }
            val port = said["port"]?.toIntOrNull()
            val socket = said["socket"]?.takeIf { it.isNotEmpty() }
            val logs = said["logs"]?.takeIf { it.isNotEmpty() }
            check(port != null && socket != null && logs != null) { "${asking.first()} does not say where its worker's files are" }
            return Installation(home, Path.of(socket), Path.of(logs).resolve("events.jsonl"), port)
        }

        /**
         * Returns the installation in the nearest directory at or above [start] that contains an
         * executable launcher. Throws if none is found.
         */
        fun above(start: Path): Installation =
            generateSequence(start.toAbsolutePath()) { it.parent }
                .firstOrNull { it.resolve(LAUNCHER).isExecutable() }
                ?.let { at(it.toRealPath()) }
                ?: error("no entangler checkout at or above $start")

        /** Returns the installation where this program was built. */
        fun current(): Installation =
            above(Path.of(Installation::class.java.protectionDomain.codeSource.location.toURI()))
    }
}

private const val LAUNCHER = "bin/entangle"
