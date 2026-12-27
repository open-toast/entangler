plugins {
    id("entangler.kotlin")
}

dependencies {
    api(libs.kotlinx.serialization.json)

    implementation(libs.clikt)
}
