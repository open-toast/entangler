package com.toasttab.entangler

import java.nio.file.Path

internal fun homeAt(root: Path): Home {
    val state = root.resolveSibling("${root.fileName}-state")
    return Home(root, 47912, Directories(state.resolve("logs"), state.resolve("cache"), state.resolve("run"), state.resolve("config")))
}
