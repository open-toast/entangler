import com.diffplug.gradle.spotless.SpotlessExtension
import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure

/** Configures Spotless to format the version catalog at [path], relative to the project directory. */
fun Project.lintVersionCatalog(path: String) {
    pluginManager.apply("com.diffplug.spotless")

    configure<SpotlessExtension> {
        toml {
            target(path)
            versionCatalog()
        }
    }
}
