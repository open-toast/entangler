package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText

private const val ROOT = """{"path": ":", "dir": ""}"""
private const val APP = """{"path": ":app", "dir": "app"}"""

class ShadowsTest {
    @Test
    fun `serializes access to a reused tree so each caller sees its own content`() {
        val engine = SyncedEngine(ROOT, APP)
        val inside = AtomicInteger()
        val overlaps = AtomicInteger()
        val threads = Executors.newFixedThreadPool(8)

        val read =
            threads.invokeAll(
                List(64) { index ->
                    Callable {
                        engine.host.shadows.kept("classpath", engine.target("app/src/A$index.kt", "class A$index\n")) { shadow ->
                            if (inside.incrementAndGet() > 1) {
                                overlaps.incrementAndGet()
                            }
                            shadow.file.readText().also { inside.decrementAndGet() }
                        }
                    }
                }
            ).map { it.get() }
        threads.shutdown()

        assertThat(overlaps.get()).isEqualTo(0)
        assertThat(read).containsExactlyElementsIn(List(64) { "class A$it\n" }).inOrder()
    }
}
