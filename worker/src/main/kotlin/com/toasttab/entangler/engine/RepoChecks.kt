package com.toasttab.entangler.engine

import com.github.benmanes.caffeine.cache.Caffeine
import com.toasttab.entangler.workspace.TreeState
import com.toasttab.entangler.workspace.Worktree
import com.toasttab.entangler.workspace.readTreeState
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

internal class RepoChecks(
    private val host: Host,
    private val pool: Pool
) {
    private class Checked(
        val findings: List<Finding>,
        val failure: String?
    )

    private class Run(
        val seen: String?,
        val jobs: List<Pool.Job>,
        val result: CompletableFuture<Analysis?>
    ) {
        fun usable(): Boolean {
            if (!result.isDone) {
                return true
            }
            val analysis = result.getNow(null) ?: return false
            return analysis.note == null
        }
    }

    private val loaders = Loaders(LOADER_LIMIT)
    private val lastMicros = ConcurrentHashMap<String, Long>()
    private val lastRuns = Caffeine.newBuilder().maximumSize(RUN_LIMIT).executor(Runnable::run).build<Path, Run>()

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
        val distribution = host.toolchain.built(worktree, DISTRIBUTION)
        val seen = "$fingerprint|${distribution?.let { host.disk.stamp(host.disk.jars(it)) }}"
        var launched = false
        val run =
            lastRuns.asMap().compute(worktree.root) { _, last ->
                last?.takeIf { it.seen == seen && it.usable() } ?: launch(worktree, priority, UNOBSERVED, seen).also { launched = true }
            }!!
        if (launched) {
            return run.result
        }
        run.jobs.forEach { pool.promote(it, priority) }
        return run.result.thenApply { it?.asCached() }
    }

    private fun launch(worktree: Worktree, priority: Int, observe: (String, Long) -> Unit, seen: String?): Run {
        val distribution = host.toolchain.built(worktree, DISTRIBUTION) ?: return Run(seen, emptyList(), CompletableFuture.completedFuture(null))
        val started = System.nanoTime()
        val jars = host.disk.jars(distribution)
        val hosted = loaders.borrow(host.disk.identity(jars), jars)
        try {
            val loader = hosted.loader
            val holder = loader.loadClass(CHECKS_HOLDER)
            val companion = holder.getField("Companion").get(null)
            val checks = (companion.javaClass.methods.first { it.name.startsWith("getCHECKS") }.invoke(companion) as List<*>).filterNotNull()
            val contextClass = loader.loadClass(CONTEXT_CLASS)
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
                    Analysis(
                        Outcome.OK,
                        all.flatMap { it.findings },
                        failures.takeIf { it.isNotEmpty() }?.joinToString("; "),
                        (System.nanoTime() - started) / 1_000,
                        false
                    )
                }
            result.whenComplete { _, _ -> loaders.release(hosted) }
            return Run(seen, jobs, result)
        } catch (failure: Exception) {
            loaders.release(hosted)
            host.report("repo checks could not start in ${worktree.root}: $failure")
            return Run(seen, emptyList(), CompletableFuture.completedFuture(null))
        }
    }

    private fun run(
        loader: ClassLoader,
        check: Any,
        contextClass: Class<*>,
        context: Any,
        root: Path,
        observe: (String, Long) -> Unit
    ): Checked {
        val started = System.nanoTime()
        var name = check.javaClass.simpleName
        try {
            return withContextLoader(loader) {
                name = check.call("getName").toString()
                val result = check.javaClass.getMethod("run", contextClass, Path::class.java).invoke(check, context, root)!!
                val fix = check.call("getFix")
                Checked(
                    (result.call("getViolations") as List<*>).filterNotNull().map {
                        Finding("repo-check", name, "${it.call("getDetail")} Fix: $fix", 0, 0)
                    },
                    null
                )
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

private const val DISTRIBUTION = "repo-checks/build/install/repo-checks/lib"
private const val CHECKS_HOLDER = "com.example.repochecks.RepoCheckList"
private const val CONTEXT_CLASS = "com.example.repochecks.CheckContext"
private const val LOADER_LIMIT = 3
private const val RUN_LIMIT = 64L
private val UNOBSERVED: (String, Long) -> Unit = { _, _ -> }
