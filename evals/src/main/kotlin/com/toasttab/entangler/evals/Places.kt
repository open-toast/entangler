package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Installation
import java.nio.file.Path

internal class Places(
    installed: () -> Installation,
    checkout: () -> Installation
) {
    val installed: Installation by lazy(installed)

    val rates: Path by lazy { checkout().home.resolve("evals/rates.json") }
}
