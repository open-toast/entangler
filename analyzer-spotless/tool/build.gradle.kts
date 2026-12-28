plugins {
    id("entangler.tool-half")
}

dependencies {
    compileOnly(libs.spotless.lib)

    testImplementation(libs.spotless.lib)

    testRuntimeOnly(libs.slf4j.nop)
}
