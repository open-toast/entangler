plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    compileOnly(libs.spotless.lib)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.spotless.lib)

    testRuntimeOnly(libs.slf4j.nop)
}

tasks.test {
    useJUnitPlatform()
}
