package com.toasttab.entangler

import kotlin.test.Test
import kotlin.test.assertEquals

private const val ROOT = """{"path": ":", "dir": ""}"""

private fun missingClasspath(app: String): String? {
    val engine = SyncedEngine(ROOT, app)
    engine.host.classpath(engine.target("app/src/main/kotlin/A.kt", "class A\n")) { return it.reason }
    return null
}

class HostTest {
    @Test
    fun `explains why a module without Android lint has no classpath`() {
        assertEquals(
            "app does not run Android lint, whose model is where a classpath comes from",
            missingClasspath("""{"path": ":app", "dir": "app"}""")
        )
    }

    @Test
    fun `no classpath until a worktree builds the module's lint model`() {
        val app = """{"path": ":app", "dir": "app", "lint": {"agp": "9.5.1", "models": ["app/build/model/debug"]}}"""

        assertEquals("no worktree has built a lint model that covers app/src/main", missingClasspath(app))
    }
}
