import org.gradle.api.Project
import org.gradle.kotlin.dsl.configure
import protokt.v1.gradle.ProtoktExtension

/** Uses protokt to generate Kotlin types only for messages and enums in the project's protobuf definitions. */
fun Project.generateProtobuf() {
    pluginManager.apply("com.toasttab.protokt.v1")

    configure<ProtoktExtension> {
        generate {
            lite()
        }
    }
}
