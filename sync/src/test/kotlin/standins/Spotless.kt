package com.toasttab.entangler.sync

import org.gradle.api.DefaultTask
import java.io.File
import java.io.Serializable
import java.nio.charset.Charset

internal class SpotlessExtension(
    private val formats: Map<String, FormatExtension>
) {
    val lineEndings = "UNIX"
    val encoding: Charset = Charsets.UTF_8
}

internal class FormatExtension(
    private val target: Any?,
    private val targetExclude: Any?,
    private val lineEndings: String?,
    private val encoding: Charset?
)

internal abstract class SpotlessTask : DefaultTask() {
    var stepsInternalRoundtrip = Roundtrip(emptyList())
}

internal class Roundtrip(
    val steps: List<Any>
)

class Step(
    val name: String,
    private val files: List<File>,
    private val paths: List<String>
) : Serializable
