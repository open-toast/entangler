import com.example.gradle.kotlin.LintKotlinConfig
import com.example.gradle.kotlin.lintKotlin
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

buildscript {
    repositories {
        maven(url = "https://repo.example.com/maven")
    }

    dependencies {
        classpath(libs.internal.gradleCommon)
    }
}

plugins {
    alias(libs.plugins.kotlin.allopen) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlinx.benchmark) apply false
    alias(libs.plugins.protokt) apply false
}

val lintConfig = LintKotlinConfig.defaults
lintKotlin(
    lintConfig.copy(
        kotlinTargets = lintConfig.kotlinTargets + "bridge-protocol/src/**/*.kt" + "bridge-shared/src/**/*.kt",
        editorConfigOverride = lintConfig.editorConfigOverride + ("max_line_length" to 145),
    )
)

subprojects {
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(libs.versions.java.toolchain.get().toInt())
            compilerOptions {
                jvmTarget.set(JvmTarget.fromTarget(libs.versions.java.target.get()))
                allWarningsAsErrors.set(true)
            }
        }
        tasks.withType<JavaCompile>().configureEach {
            options.release.set(libs.versions.java.target.get().toInt())
        }
    }
}
