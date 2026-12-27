plugins {
    id("entangler.kotlin")
    application
}

application {
    mainClass.set("com.toasttab.entangler.regression.MainKt")
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

dependencies {
    implementation(project(":worker-client"))

    implementation(libs.clikt)
    implementation(libs.kotlinx.serialization.json)
}
