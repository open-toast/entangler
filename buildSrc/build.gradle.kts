import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `kotlin-dsl`
}

val bytecode = libs.versions.java.target.get()

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(bytecode))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(bytecode.toInt())
}

dependencies {
    implementation(libs.buf.gradlePlugin)
    implementation(libs.kotlin.allopen)
    implementation(libs.kotlin.gradlePlugin)
    implementation(libs.kotlinx.benchmark.plugin)
    implementation(libs.protokt.gradlePlugin)
    implementation(libs.spotless.gradlePlugin)

}
