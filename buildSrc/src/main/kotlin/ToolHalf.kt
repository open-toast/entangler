import org.gradle.api.Project
import org.gradle.api.plugins.BasePluginExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.dependencies
import org.gradle.kotlin.dsl.project

/**
 * Configures this project as the tool half of its parent analyzer module. The jar name includes both project names. The tool
 * compiles against the parent module and shares its settings package and contract with the worker at runtime without bundling
 * either in the jar.
 */
fun Project.toolHalf() {
    val analyzer = path.substringBeforeLast(':')

    configure<BasePluginExtension> {
        archivesName.set(path.trim(':').replace(':', '-'))
    }

    dependencies {
        "compileOnly"(project(analyzer))

        "testImplementation"(project(analyzer))
        "testImplementation"(testFixtures(project(":analyzer-api")))
    }
}
