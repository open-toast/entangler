plugins {
    alias(libs.plugins.kotlin.allopen)
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlinx.benchmark)
    alias(libs.plugins.protokt)
}

val bridges by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

sourceSets {
    create("benchmarks")
}

kotlin {
    target {
        compilations.getByName("benchmarks").associateWith(compilations.getByName("main"))
    }
}

allOpen {
    annotation("org.openjdk.jmh.annotations.State")
}

protokt {
    generate {
        lite()
    }
}

benchmark {
    targets {
        register("benchmarks")
    }
    configurations {
        named("main") {
            warmups = 3
            iterations = 5
            iterationTime = 2
            iterationTimeUnit = "s"
            mode = "avgt"
            outputTimeUnit = "us"
            advanced("jvmForks", 1)
            findProperty("benchmarkInclude")?.toString()?.let { include(it) }
        }
    }
}

dependencies {
    implementation(libs.caffeine)
    implementation(libs.hdrhistogram)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.sqlite.jdbc)
    implementation(libs.tomlj)

    runtimeOnly(libs.slf4j.nop)

    testImplementation(libs.kotlin.test)

    "benchmarksImplementation"(libs.kotlinx.benchmark.runtime)

    bridges(project(":bridge-detekt"))
    bridges(project(":bridge-ktlint"))
    bridges(project(":bridge-lint"))
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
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
