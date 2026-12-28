plugins {
    id("entangler.tool-half")
}

val detektRuntime = toolClasspath("detektRuntime")
val compilerPlugin = toolClasspath("compilerPlugin")

dependencies {
    detektRuntime(libs.detekt.cli)
    compilerPlugin(libs.kotlin.allopen.compilerPlugin) {
        isTransitive = false
    }

    compileOnly(files(detektRuntime))

    testImplementation(files(detektRuntime))
}

sharedSources("tool-shared")
friendOf(detektRuntime, "detekt-core-")

fun Task.fixtures(arguments: MutableList<CommandLineArgumentProvider>) {
    val pluginJar: FileCollection = compilerPlugin
    inputs.files(pluginJar).withPropertyName("compilerPlugin").withNormalizer(ClasspathNormalizer::class)
    arguments.add(CommandLineArgumentProvider { listOf("-Dentangler.compilerPlugin=${pluginJar.singleFile}") })
}

tasks.test {
    fixtures(jvmArgumentProviders)
}

tasks.named<Mutate>("mutate") {
    fixtures(jvmArgumentProviders)
}
