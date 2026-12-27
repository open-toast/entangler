plugins {
    id("entangler.kotlin")
    application
}

application {
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

dependencies {
    "implementation"(project(":worker-client"))

    "implementation"(catalog.library("clikt"))
}
