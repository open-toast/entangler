plugins {
    `java-base`
    id("entangler.lint")
}

fun toolVersion(name: String, default: Provider<String>): String =
    providers.gradleProperty("$name.version").orElse(default).get()

val detekt = toolVersion("detekt", libs.versions.detekt)
val composeDetekt = toolVersion("compose-detekt", libs.versions.compose.detekt)
val androidLint = toolVersion("android-lint", libs.versions.android.lint)

val toolchains =
    mapOf(
        "detekt-$detekt" to "dev.detekt:detekt-cli:$detekt",
        "compose-detekt-$composeDetekt" to "io.nlopez.compose.rules:detekt:$composeDetekt",
        "android-lint-$androidLint" to "com.android.tools.lint:lint:$androidLint",
    )

val fetch =
    tasks.register("fetch") {
        group = "distribution"
        description = "Resolves each analyzer's classpath into var/tools/<name>-<version>."
    }

toolchains.forEach { (directory, coordinate) ->
    val classpath = toolClasspath(directory.replace(Regex("[^A-Za-z0-9]"), "_"))
    if (directory.startsWith("compose-detekt")) {
        classpath.exclude(group = "dev.detekt")
        classpath.exclude(group = "org.jetbrains.kotlin")
    }
    dependencies.add(classpath.name, coordinate)
    val sync =
        tasks.register<Sync>("fetch_${classpath.name}") {
            from(classpath)
            into(layout.settingsDirectory.dir("var/tools/$directory"))
        }
    fetch.configure { dependsOn(sync) }
}
