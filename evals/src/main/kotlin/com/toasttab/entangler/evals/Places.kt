package com.toasttab.entangler.evals

import com.toasttab.entangler.client.Installation
import java.nio.file.Path

internal class Places(
    home: String,
    checkout: () -> Installation
) {
    val installed = Installation(Path.of(home, ".entangler"))

    val checkout: Installation by lazy(checkout)

    val fixture: Path by lazy { this.checkout.home.resolve("regression/todo") }
    val evals: Path by lazy { this.checkout.home.resolve("evals") }
    val tasks: Path by lazy { evals.resolve("tasks.json") }
    val rates: Path by lazy { evals.resolve("rates.json") }
    val acceptance: Path by lazy { evals.resolve("acceptance") }
    val template: Path by lazy { evals.resolve("var/template") }

    val stamp: Path by lazy { evals.resolve("var/template.sha256") }
    val runs: Path by lazy { evals.resolve("var/runs") }
    val results: Path by lazy { evals.resolve("var/results.jsonl") }
    val quality: Path by lazy { results.resolveSibling(QUALITY) }
}
