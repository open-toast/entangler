plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.parcelize")
    id("dev.detekt")
    id("com.diffplug.spotless")
}

android {
    namespace = "com.example.todo"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.example.todo"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        baseline = file("lint-baseline.xml")
        checkTestSources = true
        warningsAsErrors = false
        abortOnError = true
        error += setOf("HardcodedText", "ContentDescription", "InflateParams", "VisibleForTests")
    }

    testFixtures {
        enable = true
    }
}

kotlin {
    compilerOptions {
        optIn.add("kotlin.contracts.ExperimentalContracts")
    }
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt.yml"))
    baseline = file("detekt-baseline.xml")
}

spotless {
    kotlin {
        ktlint("1.8.0")
        target("src/**/*.kt")
    }
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.annotation:annotation:1.9.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    debugImplementation(project(":debugtools"))
}

tasks.named("check") {
    dependsOn("detektMain")
}
