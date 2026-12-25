package build.buf.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import java.io.File

abstract class LintTask : DefaultTask() {
    internal abstract val bufExecutable: ConfigurableFileCollection
    internal abstract val bufConfigFile: Property<File>
    internal abstract val hasWorkspace: Property<Boolean>
    internal abstract val hasProtobufGradlePlugin: Property<Boolean>
    internal abstract val v1SyntaxOnly: Property<Boolean>
    internal abstract val candidateProtoDirs: ConfigurableFileCollection
}

abstract class WriteWorkspaceYamlTask : DefaultTask() {
    internal abstract val candidateProtoDirs: ConfigurableFileCollection
}

class BufYamlGenerator {
    fun generate(config: File?, modules: List<String>): String =
        "rules of ${config?.name}\n" + modules.joinToString("") { "module $it\n" }
}
