import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
    id("entangler.tool-half")
}

val lintRuntime = toolClasspath("lintRuntime")

configurations.compileClasspath {
    exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
}

dependencies {
    lintRuntime(libs.android.lint.cli)

    compileOnly(files(lintRuntime))

    testImplementation(files(lintRuntime))
}

sharedSources("tool-shared")
friendOf(lintRuntime, "lint-")

kotlin {
    compilerOptions {
        apiVersion.set(KotlinVersion.KOTLIN_2_2)
        freeCompilerArgs.add("-Xsuppress-version-warnings")
    }
}
