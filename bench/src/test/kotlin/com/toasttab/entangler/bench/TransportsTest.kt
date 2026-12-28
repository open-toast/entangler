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

import com.google.common.truth.Truth.assertThat
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI

class TransportsTest {
    @Test
    fun `sends JSON over a new connection for each POST and reads the response`() {
        val received = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/hook/claude") { exchange ->
            received += exchange.requestMethod
            received += exchange.requestHeaders.getFirst("Content-Type")
            received += exchange.requestHeaders.getFirst("Connection")
            received += exchange.requestBody.readAllBytes().decodeToString()
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        server.start()
        try {
            post(URI("http://127.0.0.1:${server.address.port}/hook/claude"), """{"hook_event_name":"Stop"}""")
        } finally {
            server.stop(0)
        }

        assertThat(received).containsExactly("POST", "application/json", "close", """{"hook_event_name":"Stop"}""").inOrder()
    }

    @Test
    fun `returns one line per input line until the process is closed`() {
        Served(listOf("cat")).use { served ->
            assertThat(served.exchange("one")).isEqualTo("one")
            assertThat(served.exchange("""{"id":2}""")).isEqualTo("""{"id":2}""")
        }
    }

    @Test
    fun `closing a served process succeeds even if it stopped reading`() {
        val served = Served(listOf("sh", "-c", "read line; exec 0<&-; echo ready"))
        assertThat(served.exchange("one")).isEqualTo("ready")
        assertThrows<IOException> { served.exchange("two") }

        served.close()
    }

    @Test
    fun `returns no reply once the process exits`() {
        Served(listOf("true")).use { served ->
            assertThrows<Exception> { served.exchange("one") }
        }
    }
}
