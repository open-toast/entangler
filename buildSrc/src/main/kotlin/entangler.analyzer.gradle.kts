plugins {
    id("entangler.kotlin")
}

dependencies {
    "api"(project(":analyzer-api"))

    "testImplementation"(testFixtures(project(":analyzer-api")))
}
