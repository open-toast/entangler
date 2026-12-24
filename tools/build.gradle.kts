plugins {
    `java-base`
}

fun toolVersion(name: String, default: Provider<String>): String =
    providers.gradleProperty("$name.version").orElse(default).get()

val detekt = toolVersion("detekt", libs.versions.detekt)
val composeDetekt = toolVersion("compose-detekt", libs.versions.compose.detekt)
val androidLint = toolVersion("android-lint", libs.versions.android.lint)
val ktlint = toolVersion("ktlint", libs.versions.ktlint)

val toolchains =
    mapOf(
        "detekt-$detekt" to listOf("dev.detekt:detekt-cli:$detekt"),
        "compose-detekt-$composeDetekt" to listOf("io.nlopez.compose.rules:detekt:$composeDetekt"),
        "android-lint-$androidLint" to listOf("com.android.tools.lint:lint:$androidLint"),
        "ktlint-$ktlint" to
            listOf(
                "com.pinterest.ktlint:ktlint-cli-ruleset-core:$ktlint",
                "com.pinterest.ktlint:ktlint-rule-engine:$ktlint",
                "com.pinterest.ktlint:ktlint-ruleset-standard:$ktlint",
                "org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlin.get()}",
                "org.slf4j:slf4j-nop:${libs.versions.slf4j.get()}",
            ),
    )

val fetch =
    tasks.register("fetch") {
        group = "distribution"
        description = "Resolves each analyzer's classpath into var/tools/<name>-<version>."
    }

toolchains.forEach { (directory, coordinates) ->
    val classpath =
        configurations.create(directory.replace(Regex("[^A-Za-z0-9]"), "_")) {
            isCanBeConsumed = false
            attributes {
                attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
                attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
                attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
                attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
                attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
            }
            if (directory.startsWith("compose-detekt")) {
                exclude(group = "dev.detekt")
                exclude(group = "org.jetbrains.kotlin")
            }
        }
    coordinates.forEach { dependencies.add(classpath.name, it) }
    val sync =
        tasks.register<Sync>("fetch_${classpath.name}") {
            from(classpath)
            into(rootProject.layout.projectDirectory.dir("var/tools/$directory"))
        }
    fetch.configure { dependsOn(sync) }
}
