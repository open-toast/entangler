import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    alias(libs.plugins.kotlin.jvm)
}

val lintRuntime by configurations.creating {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
    }
}

configurations.compileClasspath {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
}

dependencies {
    lintRuntime(libs.android.lint.cli)

    compileOnly(files(lintRuntime))
}

kotlin {
    sourceSets.main {
        kotlin.srcDir(rootProject.file("bridge-protocol/src/main/kotlin"))
        kotlin.srcDir(rootProject.file("bridge-shared/src/main/kotlin"))
    }
    compilerOptions {
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        freeCompilerArgs.add("-Xsuppress-version-warnings")
        freeCompilerArgs.addAll(
            lintRuntime.elements.map { jars ->
                listOf("-Xfriend-paths=" + jars.map { it.asFile }.filter { it.name.startsWith("lint-") }.joinToString(",") { it.path })
            }
        )
    }
}
