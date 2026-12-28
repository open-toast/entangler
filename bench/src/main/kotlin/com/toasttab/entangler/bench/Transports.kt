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

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.time.Duration

internal fun post(url: URI, body: String) {
    val connection = url.toURL().openConnection() as HttpURLConnection
    connection.requestMethod = "POST"
    connection.doOutput = true
    connection.connectTimeout = HTTP_LIMIT.toMillis().toInt()
    connection.readTimeout = HTTP_LIMIT.toMillis().toInt()
    connection.setRequestProperty("Content-Type", "application/json")
    connection.setRequestProperty("Connection", "close")
    connection.outputStream.use { it.write(body.toByteArray()) }
    connection.inputStream.use { it.readAllBytes() }
}

internal class Served(
    command: List<String>
) : Exchange {
    private val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    private val writer = process.outputStream.bufferedWriter()
    private val reader = process.inputStream.bufferedReader()

    override fun exchange(line: String): String {
        writer.write(line + "\n")
        writer.flush()
        return reader.readLine() ?: error("the process ended without an answer")
    }

    override fun close() {
        try {
            writer.close()
        } catch (_: IOException) {
        }
        process.waitFor()
    }
}

private val HTTP_LIMIT = Duration.ofSeconds(120)
