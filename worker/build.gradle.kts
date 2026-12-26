plugins {
    id("entangler.kotlin")
    id("entangler.benchmarks")
}

val bridges =
    configurations.create("bridges") {
        isCanBeConsumed = false
        isTransitive = false
    }

val syncLogic =
    configurations.create("syncLogic") {
        isCanBeConsumed = false
        isTransitive = false
    }

val syncPlugins =
    configurations.create("syncPlugins") {
        isCanBeConsumed = false
    }

val ktlintFixture = toolClasspath("ktlintFixture")
val bufFixture = bufExecutable("bufFixture")

dependencies {
    implementation(project(":bridge-protocol"))
    implementation(project(":harness-api"))
    implementation(libs.caffeine)
    implementation(libs.hdrhistogram)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.tomlj)

    runtimeOnly(project(":harness-claude"))
    runtimeOnly(project(":harness-codex"))

    testImplementation(project(":harness-claude"))
    testImplementation(project(":harness-codex"))
    testImplementation(gradleTestKit())

    "benchmarksImplementation"(project(":harness-claude"))

    syncLogic(project(":sync"))

    syncPlugins(libs.buf.gradlePlugin)
    syncPlugins(libs.detekt.gradlePlugin)
    syncPlugins(libs.kotlin.gradlePlugin)
    syncPlugins(libs.protobuf.gradlePlugin)
    syncPlugins(libs.spotless.gradlePlugin)

    ktlintFixture(libs.ktlint.cli)

    bridges(libs.kotlin.stdlib)
    bridges(libs.slf4j.api)
    bridges(libs.slf4j.nop)
    bridges(project(":bridge-detekt"))
    bridges(project(":bridge-lint"))
    bridges(project(":bridge-spotless"))
}

fun Task.fixtures(arguments: MutableList<CommandLineArgumentProvider>) {
    val launcher = layout.settingsDirectory.file("bin/entangle")
    val syncScript = layout.settingsDirectory.file("sync/model.init.gradle")
    val logicJar: FileCollection = syncLogic
    val pluginJars: FileCollection = syncPlugins
    val bridgeJars: FileCollection = bridges
    val ktlintJars: FileCollection = ktlintFixture
    val ktlint = libs.versions.ktlint.get()
    val bufExe: FileCollection = bufFixture
    val buf = libs.versions.buf.asProvider().get()
    inputs.file(launcher).withPropertyName("launcher").withPathSensitivity(PathSensitivity.NONE)
    inputs.file(syncScript).withPropertyName("syncScript").withPathSensitivity(PathSensitivity.NONE)
    inputs.files(logicJar).withPropertyName("syncLogic").withNormalizer(ClasspathNormalizer::class)
    inputs.files(pluginJars).withPropertyName("syncPlugins").withNormalizer(ClasspathNormalizer::class)
    inputs.files(bridgeJars).withPropertyName("bridges").withNormalizer(ClasspathNormalizer::class)
    inputs.files(ktlintJars).withPropertyName("ktlintFixture").withNormalizer(ClasspathNormalizer::class)
    inputs.property("ktlint", ktlint)
    inputs.files(bufExe).withPropertyName("bufExe").withPathSensitivity(PathSensitivity.NONE)
    inputs.property("buf", buf)
    arguments.add(
        CommandLineArgumentProvider {
            listOf(
                "-Dentangler.launcher=${launcher.asFile}",
                "-Dentangler.syncScript=${syncScript.asFile}",
                "-Dentangler.syncLogic=${logicJar.singleFile}",
                "-Dentangler.syncPlugins=${pluginJars.asPath}",
                "-Dentangler.bridges=${bridgeJars.asPath}",
                "-Dentangler.ktlintJars=${ktlintJars.asPath}",
                "-Dentangler.ktlint=$ktlint",
                "-Dentangler.bufExe=${bufExe.singleFile}",
                "-Dentangler.buf=$buf",
            )
        }
    )
}

tasks.test {
    fixtures(jvmArgumentProviders)
}

tasks.named<Mutate>("mutate") {
    fixtures(jvmArgumentProviders)
}

val stampCommit =
    tasks.register("stampCommit") {
        val commit =
            providers.exec {
                commandLine("git", "-C", layout.settingsDirectory.asFile.path, "rev-parse", "HEAD")
                isIgnoreExitValue = true
            }.standardOutput.asText.map { it.trim() }
        val stamp = layout.buildDirectory.file("stamp/commit")
        inputs.property("commit", commit)
        outputs.file(stamp)
        doLast {
            stamp.get().asFile.writeText(commit.get() + "\n")
        }
    }

tasks.register<Sync>("dist") {
    group = "distribution"
    description = "Assembles the worker, its analyzer bridges and the sync under the root build/dist directory, or the one -Pdist names."
    into(layout.settingsDirectory.dir(providers.gradleProperty("dist").orElse("build/dist")))
    from(stampCommit)
    into("lib") {
        from(configurations.runtimeClasspath)
        from(tasks.jar)
    }
    into("bridges") {
        from(bridges)
    }
    into("sync") {
        from(syncLogic)
        from(layout.settingsDirectory.file("sync/model.init.gradle"))
    }
}
