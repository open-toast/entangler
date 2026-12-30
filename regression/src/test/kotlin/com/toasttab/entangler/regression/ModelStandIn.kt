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

package com.toasttab.entangler.regression

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.io.path.writeText

fun main(arguments: Array<String>) {
    val port = arguments[arguments.indexOf("--port") + 1].toInt()
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0)
    server.createContext("/") { exchange ->
        exchange.sendResponseHeaders(ANSWERED, -1)
        exchange.close()
    }
    server.start()
}

internal fun modelStandIn(directory: Path): Path {
    val java = ProcessHandle.current().info().command().orElseThrow()
    val classes =
        listOf(Stage::class.java, Unit::class.java).joinToString(":") {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }
    val executable = directory.resolve("llmposter")
    executable.writeText("#!/bin/sh\nexec \"$java\" -cp \"$classes\" com.toasttab.entangler.regression.ModelStandInKt \"\$@\"\n")
    executable.toFile().setExecutable(true)
    return executable
}

private const val ANSWERED = 200
