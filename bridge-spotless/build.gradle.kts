plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    compileOnly(libs.spotless.lib)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.spotless.lib)
    testImplementation(libs.truth)

    testRuntimeOnly(libs.junit.platformLauncher)
    testRuntimeOnly(libs.slf4j.nop)
}

tasks.test {
    useJUnitPlatform()
}

kotlin {
    sourceSets.main {
        kotlin.srcDir(rootProject.file("bridge-protocol/src/main/kotlin"))
    }
}
