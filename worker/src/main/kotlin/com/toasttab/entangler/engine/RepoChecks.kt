package com.toasttab.entangler.engine

import com.toasttab.entangler.workspace.Worktree
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal class RepoChecks(private val host: Host, private val pool: Pool) {
    private class Checked(val findings: List<Finding>, val failure: String?)

    private val loaders = Loaders(LOADER_LIMIT, host.disk)
    private val lastMicros = ConcurrentHashMap<String, Long>()

    fun start(worktree: Worktree, priority: Int, observe: (String, Long) -> Unit): CompletableFuture<Analysis?> {
        val profile = worktree.profile.repoChecks ?: return CompletableFuture.completedFuture(null)
        val distribution = host.toolchain.built(worktree, profile.distribution) ?: return CompletableFuture.completedFuture(null)
        val started = System.nanoTime()
        try {
            val loader = loaders.get(emptyList(), host.disk.jars(distribution)).loader
            val holder = loader.loadClass(profile.checksHolder)
            val companion = holder.getField("Companion").get(null)
            val checks = (companion.javaClass.methods.first { it.name.startsWith("getCHECKS") }.invoke(companion) as List<*>).filterNotNull()
            val contextClass = loader.loadClass(profile.contextClass)
            val context = contextClass.getConstructor(Path::class.java).newInstance(worktree.root)
            val runs = checks.associateWith { CompletableFuture<Checked>() }
            runs.entries.sortedByDescending { (check, _) -> lastMicros[check.javaClass.name] ?: Long.MAX_VALUE }.forEach { (check, done) ->
                pool.submit(priority, null) { done.complete(run(loader, check, contextClass, context, worktree.root, observe)) }
            }
            return CompletableFuture.allOf(*runs.values.toTypedArray()).thenApply {
                val all = runs.values.map { it.join() }
                val failures = all.mapNotNull { it.failure }
                Analysis(Outcome.OK, all.flatMap { it.findings }, failures.takeIf { it.isNotEmpty() }?.joinToString("; "), (System.nanoTime() - started) / 1_000, false)
            }
        } catch (failure: Exception) {
            host.report("repo checks could not start in ${worktree.root}: $failure")
            return CompletableFuture.completedFuture(null)
        }
    }

    private fun run(loader: ClassLoader, check: Any, contextClass: Class<*>, context: Any, root: Path, observe: (String, Long) -> Unit): Checked {
        val started = System.nanoTime()
        var name = check.javaClass.simpleName
        try {
            return withContextLoader(loader) {
                name = check.call("getName").toString()
                val result = check.javaClass.getMethod("run", contextClass, Path::class.java).invoke(check, context, root)!!
                val fix = check.call("getFix")
                Checked((result.call("getViolations") as List<*>).filterNotNull().map { Finding("repo-check", name, "${it.call("getDetail")} Fix: $fix", 0, 0) }, null)
            }
        } catch (failure: Throwable) {
            return Checked(emptyList(), "$name: ${(failure as? ReflectiveOperationException)?.cause ?: failure}")
        } finally {
            val micros = (System.nanoTime() - started) / 1_000
            lastMicros[check.javaClass.name] = micros
            observe(name, micros)
        }
    }
}

private const val LOADER_LIMIT = 3
