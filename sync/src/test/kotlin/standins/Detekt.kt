package dev.detekt.gradle

import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.SourceTask

abstract class Detekt : SourceTask() {
    abstract val detektClasspath: ConfigurableFileCollection
    abstract val pluginClasspath: ConfigurableFileCollection
    abstract val libraries: ConfigurableFileCollection
    abstract val config: ConfigurableFileCollection
    abstract val baseline: RegularFileProperty
    abstract val buildUponDefaultConfig: Property<Boolean>
    abstract val jvmTarget: Property<String>
}

abstract class DetektExtension {
    abstract val toolVersion: Property<String>
}
