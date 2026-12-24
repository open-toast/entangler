package com.toasttab.entangler

import com.toasttab.entangler.workspace.catalogVersions
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

private fun catalog(text: String): Path =
    Files.createTempFile("catalog", ".toml").also {
        it.toFile().deleteOnExit()
        it.writeText(text)
    }

class CatalogTest {
    @Test
    fun `reads only the versions table`() {
        val versions =
            catalogVersions(
                catalog(
                    """
                    [versions]
                    detekt = "2.0.0-alpha.8"
                    android-lint = "32.5.1" # follows the Android Gradle plugin
                    guava = { strictly = "33.3.0-jre" }
                    kotlin = { require = "2.5.0", prefer = "2.5.20" }

                    [libraries]
                    detekt-cli = { module = "dev.detekt:detekt-cli", version.ref = "detekt" }
                    plain = "com.example:plain:1.0"

                    [plugins]
                    kotlin = { id = "org.jetbrains.kotlin.jvm", version = "2.5.0" }
                    """.trimIndent()
                )
            )

        assertEquals(mapOf("detekt" to "2.0.0-alpha.8", "android-lint" to "32.5.1", "guava" to "33.3.0-jre", "kotlin" to "2.5.0"), versions)
    }

    @Test
    fun `returns no versions when the catalog has no versions table`() {
        assertEquals(emptyMap(), catalogVersions(catalog("[libraries]\nplain = \"com.example:plain:1.0\"\n")))
    }
}
