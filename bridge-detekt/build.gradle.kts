plugins {
    alias(libs.plugins.kotlin.jvm)
}

val detektRuntime by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

dependencies {
    detektRuntime(libs.detekt.cli)

    compileOnly(files(detektRuntime))

    testImplementation(files(detektRuntime))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.truth)

    testRuntimeOnly(libs.junit.platformLauncher)
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--sun-misc-unsafe-memory-access=allow", "--enable-native-access=ALL-UNNAMED")
}

kotlin {
    sourceSets.main {
        kotlin.srcDir(rootProject.file("bridge-protocol/src/main/kotlin"))
        kotlin.srcDir(rootProject.file("bridge-shared/src/main/kotlin"))
    }
    compilerOptions {
        freeCompilerArgs.addAll(
            detektRuntime.elements.map { jars ->
                listOf("-Xfriend-paths=" + jars.map { it.asFile }.filter { it.name.startsWith("detekt-core-") }.joinToString(",") { it.path })
            }
        )
    }
}
