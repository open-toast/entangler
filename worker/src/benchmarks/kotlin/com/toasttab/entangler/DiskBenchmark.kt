package com.toasttab.entangler

import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import java.nio.file.Files
import kotlin.io.path.writeText

private const val CLASSPATH_FILES = 300
private const val SETTINGS_FILES = 8
private const val CONTENT_LINES = 600

@State(Scope.Benchmark)
class DiskBenchmark {
    private val directory = Files.createTempDirectory("disk")
    private val files = List(CLASSPATH_FILES) { index -> directory.resolve("library-$index.jar").also { it.writeText("content $index") } }
    private val settings = files.take(SETTINGS_FILES)
    private val disk = Disk(FRESH_MILLIS)
    private val content = "    val answer = compute(41) + 1\n".repeat(CONTENT_LINES)

    @TearDown
    fun delete() {
        directory.toFile().deleteRecursively()
    }

    @Benchmark
    fun stampOfClasspath(): String =
        disk.stamp(files)

    @Benchmark
    fun identityOfSettings(): String =
        disk.identity(settings)

    @Benchmark
    fun hashOfContent(): String =
        sha256(content)
}
