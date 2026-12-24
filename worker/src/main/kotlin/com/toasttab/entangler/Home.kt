package com.toasttab.entangler

import java.nio.file.Path

internal class Home(val root: Path) {
    val run: Path = root.resolve("var/run")
    val socket: Path = run.resolve("worker.sock")
    val lock: Path = run.resolve("worker.lock")
    val token: Path = run.resolve("token")
    val port: Path = root.resolve("var/port")
    val mode: Path = root.resolve("var/mode")
    val detektPath: Path = root.resolve("var/detekt-path")
    val lintPath: Path = root.resolve("var/lint-path")
    val repos: Path = root.resolve("var/repos.json")
    val update: Path = root.resolve("var/update.json")
    val commit: Path = root.resolve("build/dist/commit")
    val cache: Path = root.resolve("var/cache")
    val logs: Path = root.resolve("var/log")
    val metrics: Path = root.resolve("var/metrics")
    val tools: Path = root.resolve("var/tools")
    val scratch: Path = root.resolve("var/tmp")
    val profiles: Path = root.resolve("profiles")
    val bridges: Path = root.resolve("build/dist/bridges")
    val launcher: Path = root.resolve("bin/entangler")
    val mcpLauncher: Path = root.resolve("bin/entangler-mcp")
}
