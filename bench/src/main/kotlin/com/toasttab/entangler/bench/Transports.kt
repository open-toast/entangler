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
