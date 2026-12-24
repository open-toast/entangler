package com.toasttab.entangler.workspace

import com.toasttab.entangler.bool
import com.toasttab.entangler.list
import com.toasttab.entangler.lists
import com.toasttab.entangler.obj
import com.toasttab.entangler.str
import com.toasttab.entangler.strings
import kotlinx.serialization.json.JsonObject

internal class Profile(source: JsonObject) {
    val name: String = source.str("name") ?: "unnamed"
    val exclude: List<String> = source.strings("exclude")
    val versionCatalog: String = source.str("versionCatalog") ?: "gradle/libs.versions.toml"
    val models: ModelProfile = ModelProfile(source.obj("models") ?: JsonObject(emptyMap()))
    val detekt: DetektProfile? = source.obj("detekt")?.let(::DetektProfile)
    val lint: LintProfile? = source.obj("lint")?.let(::LintProfile)
    val ktlint: KtlintProfile? = source.obj("ktlint")?.let(::KtlintProfile)
    val repoChecks: RepoCheckProfile? = source.obj("repoChecks")?.let(::RepoCheckProfile)
    val tasks: List<TaskProfile> = source.list("tasks").filterIsInstance<JsonObject>().map(::TaskProfile)
}

internal class TaskProfile(source: JsonObject) {
    val names: Set<String> = source.strings("names").toSet()
    val analyzers: Set<String> = source.strings("analyzers").toSet()
    val formats: Boolean = source.bool("formats")
    val alsoReads: Scope = Scope(source.strings("alsoReads"))
}

internal class BuiltArtifact(source: JsonObject) {
    val path: String = source.str("path").orEmpty()
}

internal class Scope(patterns: List<String>) {
    private val regexes = patterns.map(::Regex)

    fun covers(relPath: String): Boolean =
        regexes.any { it.containsMatchIn(relPath) }
}

internal class ModelProfile(source: JsonObject) {
    val variants: List<String> = source.strings("variants").ifEmpty { listOf("debug") }

    val locations: List<String> = source.strings("locations").flatMap(::each)

    val fallbackClasses: List<String> = source.strings("fallbackClasses").flatMap(::each)

    val dependencyJars: List<List<String>> =
        source.lists("dependencyJars").flatMap { jars -> if (jars.any(VARIANT::containsMatchIn)) variants.map { variant -> jars.map { fill(it, variant) } } else listOf(jars) }

    private fun each(path: String): List<String> =
        if (VARIANT.containsMatchIn(path)) variants.map { fill(path, it) } else listOf(path)

    private fun fill(path: String, variant: String): String =
        path.replace("{variant}", variant).replace("{Variant}", variant.replaceFirstChar(Char::uppercaseChar))
}

private val VARIANT = Regex("""\{[vV]ariant}""")

internal class DetektMode(source: JsonObject) {
    val files: Scope = Scope(source.strings("files"))
    val configs: List<String> = source.strings("configs")
    val composeConfig: String? = source.str("composeConfig")
    val baseline: String? = source.str("baseline")
    val buildUponDefaultConfig: Boolean = source.bool("buildUponDefaultConfig")
}

internal class DetektProfile(source: JsonObject) {
    val version: String = source.str("version") ?: "detekt"
    val composeVersion: String? = source.str("composeVersion")
    val composeMarker: String? = source.str("composeMarker")
    val jvmTarget: String = source.str("jvmTarget") ?: "21"
    val rules: BuiltArtifact? = source.obj("rules")?.let(::BuiltArtifact)
    val light: DetektMode? = source.obj("light")?.let(::DetektMode)
    val full: DetektMode? = source.obj("full")?.let(::DetektMode)
}

internal class LintProfile(source: JsonObject) {
    val version: String = source.str("version") ?: "android-lint"
    val files: Scope = Scope(source.strings("files"))
    val checks: BuiltArtifact? = source.obj("checks")?.let(::BuiltArtifact)
    val config: String? = source.str("config")
    val baseline: String? = source.str("baseline")
    val ignoredIssues: Set<String> = source.strings("ignoredIssues").toSet()
}

internal class KtlintProfile(source: JsonObject) {
    val version: String = source.str("version") ?: "ktlint"
    val files: Scope = Scope(source.strings("files"))
    val rules: BuiltArtifact? = source.obj("rules")?.let(::BuiltArtifact)
    val editorConfig: String = source.str("editorConfig") ?: ".editorconfig"
}

internal class RepoCheckProfile(source: JsonObject) {
    val distribution: BuiltArtifact? = source.obj("distribution")?.let(::BuiltArtifact)
    val checksHolder: String = source.str("checksHolder").orEmpty()
    val contextClass: String = source.str("contextClass").orEmpty()
}
