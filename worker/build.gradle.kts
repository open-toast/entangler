plugins {
    alias(libs.plugins.kotlin.jvm)
}

val bridges by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test)

    bridges(project(":bridge-detekt"))
    bridges(project(":bridge-ktlint"))
    bridges(project(":bridge-lint"))
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<Sync>("dist") {
    group = "distribution"
    description = "Assembles the worker and its analyzer bridges under the root build/dist directory."
    into(rootProject.layout.buildDirectory.dir("dist"))
    into("lib") {
        from(configurations.runtimeClasspath)
        from(tasks.jar)
    }
    into("bridges") {
        from(bridges)
    }
}
