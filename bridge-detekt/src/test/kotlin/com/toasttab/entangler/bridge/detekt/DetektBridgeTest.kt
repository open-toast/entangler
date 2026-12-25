package com.toasttab.entangler.bridge.detekt

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.Request
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors

private val directory = Files.createTempDirectory("detekt-bridge")
private val jar = directory.resolve("lib.jar").also { write(it, directory.resolve("work"), "Api" to "public class Api {}") }

private fun file(index: Int): Request =
    request("shared", directory, jar, "package app\n\nfun unknown(): Int = missing${index}x()\n") +
        ("relPath" to "src/main/kotlin/app/File$index.kt")

class DetektBridgeTest {
    @Test
    fun `skips rules and reports the error location for syntax or compiler errors`() {
        val bridge = DetektBridge()
        try {
            val clean = bridge.apply(request("shared", directory, jar, "package app\n\nfun f() {\n}\n"))
            val markers = bridge.apply(request("shared", directory, jar, "package app\n\nfun f() {\n}\n<<<<<<< HEAD\n"))
            val unresolved = bridge.apply(request("shared", directory, jar, "package app\n\nfun f() {\n    missing()\n}\n"))

            assertThat(clean["errors"] as List<*>).isEmpty()
            assertThat((clean["issues"] as List<*>).map { (it as List<*>)[0] }).contains("EmptyFunctionBlock")
            assertThat((markers["errors"] as List<*>).map { (it as List<*>)[0] }).containsExactly("5")
            assertThat(markers["issues"] as List<*>).isEmpty()
            assertThat((unresolved["errors"] as List<*>).map { (it as List<*>)[0] }).containsExactly("4")
            assertThat(unresolved["issues"] as List<*>).isEmpty()
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `concurrent requests sharing a typed setup each get results for their own file`() {
        val bridge = DetektBridge()
        val threads = Executors.newFixedThreadPool(8)
        try {
            val replies = threads.invokeAll(List(48) { index -> Callable { bridge.apply(file(index)) } }).map { it.get() }

            replies.forEachIndexed { index, reply ->
                assertThat((reply["errors"] as List<*>).single().toString()).contains("missing${index}x")
            }
        } finally {
            threads.shutdown()
            bridge.close()
        }
    }

    @Test
    fun `closes the setup on failure and rebuilds it on the next request`() {
        val bridge = DetektBridge()
        try {
            bridge.apply(file(0))
            val broken = Files.writeString(directory.resolve("baseline.xml"), "not a baseline")

            assertThat(runCatching { bridge.apply(file(1) + ("baseline" to broken.toString())) }.isFailure).isTrue()
            assertThat(bridge.apply(file(2))["reused"]).isEqualTo(false)
            assertThat(bridge.apply(file(3))["reused"]).isEqualTo(true)
        } finally {
            bridge.close()
        }
    }
}
