package com.toasttab.entangler.engine

import com.toasttab.entangler.workspace.TreeState
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal class RepoChecks(private val host: Host, private val pool: Pool) {
    private class Checked(val findings: List<Finding>, val failure: String?)

    private class Run(val seen: String?, val jobs: List<Pool.Job>, val result: CompletableFuture<Analysis?>) {
        fun usable(): Boolean {
            if (!result.isDone) {
                return true
            }
            val analysis = result.getNow(null) ?: return false
            return analysis.note == null
        }
    }

    private val loaders = Loaders(LOADER_LIMIT, host.disk)
    private val lastMicros = ConcurrentHashMap<String, Long>()
    private val lastRuns =
        object : LinkedHashMap<Path, Run>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<Path, Run>): Boolean =
                size > RUN_LIMIT
        }

    fun start(worktree: Worktree, priority: Int, observe: (String, Long) -> Unit): CompletableFuture<Analysis?> =
        launch(worktree, priority, observe, null).result

    fun current(worktree: Worktree, priority: Int, tree: TreeState?): CompletableFuture<Analysis?> {
        if (tree != null) {
            return reuse(worktree, priority, tree.fingerprint)
        }
        val read = CompletableFuture<TreeState?>()
        pool.submit(priority, null) { read.complete(readTreeState(worktree.root)) }
        return read.thenCompose { if (it == null) start(worktree, priority, UNOBSERVED) else reuse(worktree, priority, it.fingerprint) }
    }

    private fun reuse(worktree: Worktree, priority: Int, fingerprint: String): CompletableFuture<Analysis?> {
        val distribution = worktree.profile.repoChecks?.let { host.toolchain.built(worktree, it.distribution) }
        val seen = "$fingerprint|${distribution?.let { host.disk.stamp(host.disk.jars(it)) }}"
        return synchronized(lastRuns) {
            val last = lastRuns[worktree.root]
            if (last != null && last.seen == seen && last.usable()) {
                last.jobs.forEach { pool.promote(it, priority) }
                last.result.thenApply { it?.asCached() }
            } else {
                launch(worktree, priority, UNOBSERVED, seen).also { lastRuns[worktree.root] = it }.result
            }
        }
    }

    private fun launch(worktree: Worktree, priority: Int, observe: (String, Long) -> Unit, seen: String?): Run {
        val profile = worktree.profile.repoChecks ?: return Run(seen, emptyList(), CompletableFuture.completedFuture(null))
        val distribution = host.toolchain.built(worktree, profile.distribution) ?: return Run(seen, emptyList(), CompletableFuture.completedFuture(null))
        val started = System.nanoTime()
        try {
            val loader = loaders.get(emptyList(), host.disk.jars(distribution)).loader
            val holder = loader.loadClass(profile.checksHolder)
            val companion = holder.getField("Companion").get(null)
            val checks = (companion.javaClass.methods.first { it.name.startsWith("getCHECKS") }.invoke(companion) as List<*>).filterNotNull()
            val contextClass = loader.loadClass(profile.contextClass)
            val context = contextClass.getConstructor(Path::class.java).newInstance(worktree.root)
            val runs = checks.associateWith { CompletableFuture<Checked>() }
            val jobs =
                runs.entries.sortedByDescending { (check, _) -> lastMicros[check.javaClass.name] ?: Long.MAX_VALUE }.map { (check, done) ->
                    pool.submit(priority, null) { done.complete(run(loader, check, contextClass, context, worktree.root, observe)) }
                }
            val result =
                CompletableFuture.allOf(*runs.values.toTypedArray()).thenApply<Analysis?> {
                    val all = runs.values.map { it.join() }
                    val failures = all.mapNotNull { it.failure }
                    Analysis(Outcome.OK, all.flatMap { it.findings }, failures.takeIf { it.isNotEmpty() }?.joinToString("; "), (System.nanoTime() - started) / 1_000, false)
                }
            return Run(seen, jobs, result)
        } catch (failure: Exception) {
            host.report("repo checks could not start in ${worktree.root}: $failure")
            return Run(seen, emptyList(), CompletableFuture.completedFuture(null))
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
private const val RUN_LIMIT = 64
private val UNOBSERVED: (String, Long) -> Unit = { _, _ -> }
