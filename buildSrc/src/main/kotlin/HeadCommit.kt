import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import javax.inject.Inject

/** A value source for the checkout's current commit, or an empty string if Git or its metadata is missing. */
abstract class HeadCommit : ValueSource<String, HeadCommit.Parameters> {
    interface Parameters : ValueSourceParameters {
        val checkout: DirectoryProperty
    }

    @get:Inject
    abstract val exec: ExecOperations

    override fun obtain(): String =
        try {
            val output = ByteArrayOutputStream()
            val result =
                exec.exec {
                    commandLine("git", "-C", parameters.checkout.get().asFile.path, "rev-parse", "HEAD")
                    standardOutput = output
                    errorOutput = ByteArrayOutputStream()
                    isIgnoreExitValue = true
                }
            if (result.exitValue == 0) output.toString().trim() else ""
        } catch (_: Exception) {
            ""
        }
}
