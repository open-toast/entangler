package com.toasttab.entangler.workspace

import com.toasttab.entangler.bool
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
    val main: List<String> = source.strings("main")
    val test: List<String> = source.strings("test")
    val fallbackClasses: List<String> = source.strings("fallbackClasses")

    val dependencyJars: List<List<String>> = source.lists("dependencyJars")
    val mainSourceSet: Regex = Regex(source.str("mainSourceSet") ?: "main")
    val testSourceSet: Regex = Regex(source.str("testSourceSet") ?: "test")
}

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
