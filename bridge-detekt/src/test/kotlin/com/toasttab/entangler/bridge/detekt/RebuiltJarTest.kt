package com.toasttab.entangler.bridge.detekt

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.bridge.Request
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.readBytes
import kotlin.io.path.writeText

class RebuiltJarTest {
    @Test
    fun `a new setup sees the updated contents of a rebuilt jar`() {
        val directory = Files.createTempDirectory("rebuilt-jar")
        val jar = directory.resolve("lib.jar")
        val bridge = DetektBridge()
        try {
            write(jar, directory.resolve("first"), "Api" to "public class Api { public static int one() { return 1; } }")
            val first = bridge.apply(request("first", directory, jar, "package app\n\nfun one(): Int = lib.Api.one()\n"))
            assertThat(first["errors"] as List<*>).isEmpty()

            write(
                jar,
                directory.resolve("second"),
                "Api" to "public class Api { public static int two() { return 2; } }",
                "Added" to "public class Added { public static int three() { return 3; } }",
            )
            Files.setLastModifiedTime(jar, FileTime.from(Files.getLastModifiedTime(jar).toInstant() + Duration.ofSeconds(2)))
            val second = bridge.apply(request("second", directory, jar, "package app\n\nfun two(): Int = lib.Api.two() + lib.Added.three()\n"))
            assertThat(second["errors"] as List<*>).isEmpty()
        } finally {
            bridge.close()
        }
    }
}

private val stdlib = Path.of(Unit::class.java.protectionDomain.codeSource.location.toURI()).toString()

internal fun request(setup: String, base: Path, jar: Path, content: String): Request =
    mapOf(
        "setup" to setup,
        "limit" to 4,
        "full" to true,
        "basePath" to base.toString(),
        "configs" to emptyList<String>(),
        "buildUponDefaultConfig" to true,
        "plugins" to emptyList<String>(),
        "classpath" to listOf(jar.toString(), stdlib),
        "friends" to emptyList<String>(),
        "jvmTarget" to "21",
        "relPath" to "src/main/kotlin/app/File.kt",
        "content" to content,
    )

internal fun write(jar: Path, work: Path, vararg classes: Pair<String, String>) {
    val sources = work.resolve("src/lib").createDirectories()
    val output = work.resolve("classes").createDirectories()
    val files =
        classes.map { (name, body) ->
            sources.resolve("$name.java").also { it.writeText("package lib;\n$body\n") }.toString()
        }
    val exit = ToolProvider.getSystemJavaCompiler().run(null, null, null, "--release", "21", "-d", output.toString(), *files.toTypedArray())
    check(exit == 0) { "javac failed" }
    JarOutputStream(jar.outputStream()).use { out ->
        classes.forEach { (name, _) ->
            out.putNextEntry(JarEntry("lib/$name.class"))
            out.write(output.resolve("lib/$name.class").readBytes())
            out.closeEntry()
        }
    }
}
