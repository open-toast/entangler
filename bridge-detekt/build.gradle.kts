plugins {
    id("entangler.bridge")
}

val detektRuntime = toolClasspath("detektRuntime")

dependencies {
    detektRuntime(libs.detekt.cli)

    compileOnly(files(detektRuntime))

    testImplementation(files(detektRuntime))
}

sharedSources("bridge-shared")
friendOf(detektRuntime, "detekt-core-")
