package build.buf.gradle

import org.gradle.api.Task
import java.io.File

fun Task.makeMangledRelativizedPathStr(directory: File): String =
    directory.relativeTo(project.projectDir).path.replace('/', '-')
