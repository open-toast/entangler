package com.toasttab.entangler.client

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

internal fun tree(root: Path, vararg files: Pair<String, String>): Path {
    files.forEach { (name, content) -> root.resolve(name).also { it.parent.createDirectories() }.writeText(content) }
    return root
}
