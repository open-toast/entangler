package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.classpath
import org.junit.jupiter.api.Test

private const val ROOT = """{"path": ":", "dir": ""}"""

private fun missingClasspath(app: String): String? {
    val engine = SyncedEngine(ROOT, app)
    engine.host.classpath(engine.target("app/src/main/kotlin/A.kt", "class A\n")) { return it.reason }
    return null
}

class HostTest {
    @Test
    fun `explains why a module without Android lint has no classpath`() {
        val reason = missingClasspath("""{"path": ":app", "dir": "app"}""")

        assertThat(reason).isEqualTo("app does not run Android lint, whose model is where a classpath comes from")
    }

    @Test
    fun `no classpath until a worktree builds the module's lint model`() {
        val app = """{"path": ":app", "dir": "app", "lint": {"agp": "9.5.1", "models": ["app/build/model/debug"]}}"""

        assertThat(missingClasspath(app)).isEqualTo("no worktree has built a lint model that covers app/src/main")
    }
}
