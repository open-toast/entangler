package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private val NAMED =
    mapOf(
        "ENTANGLER_PORT" to "47916",
        "ENTANGLER_LOGS" to "/state/logs",
        "ENTANGLER_CACHE" to "/state/cache",
        "ENTANGLER_RUNTIME" to "/run/entangler",
        "ENTANGLER_CONFIG" to "/state/config",
    )

class HomeTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `stores worker files in the launcher-specified directories and leaves the installation untouched`() {
        val home = homeOf(root, NAMED)!!

        assertThat(home.port).isEqualTo(47916)
        assertThat(
            listOf(home.logs, home.cache, home.run).map {
                it.toString()
            }
        ).containsExactly("/state/logs", "/state/cache", "/run/entangler").inOrder()
        assertThat(
            listOf(home.socket, home.lock).map {
                it.toString()
            }
        ).containsExactly("/run/entangler/worker.sock", "/run/entangler/worker.lock")
        assertThat(listOf(home.sync, home.scratch, home.update).map { it.toString() })
            .containsExactly("/state/cache/sync", "/state/cache/tmp", "/state/cache/update.json")
            .inOrder()
        assertThat(home.mode.toString()).isEqualTo("/state/config/mode")
        assertThat(home.launcher).isEqualTo(root.resolve("bin/entangle"))
    }

    @Test
    fun `a worker started without the launcher has no port, directories or home`() {
        assertThat(NAMED.keys.map { homeOf(root, NAMED - it) }.distinct()).containsExactly(null)
        assertThat(homeOf(root, NAMED + ("ENTANGLER_PORT" to "http"))).isNull()
        assertThat(homeOf(root, NAMED + ("ENTANGLER_LOGS" to ""))).isNull()
    }

    @Test
    fun `uses local sync and bridge builds in a checkout and packaged copies beside the launcher directory`() {
        val checkout = homeOf(root.resolve("checkout"), NAMED)!!
        val unpacked = root.resolve("unpacked")
        unpacked.resolve("lib").createDirectories().resolve("worker.jar").writeText("")
        val distribution = homeOf(unpacked, NAMED)!!

        assertThat(checkout.source).isTrue()
        assertThat(checkout.bridges).isEqualTo(root.resolve("checkout/build/install/worker/bridges"))
        assertThat(checkout.syncScript).isEqualTo(root.resolve("checkout/build/install/worker/sync/model.init.gradle"))
        assertThat(checkout.syncLogic).isEqualTo(root.resolve("checkout/build/install/worker/sync/sync.jar"))
        assertThat(distribution.source).isFalse()
        assertThat(distribution.bridges).isEqualTo(unpacked.resolve("bridges"))
        assertThat(distribution.syncScript).isEqualTo(unpacked.resolve("sync/model.init.gradle"))
        assertThat(distribution.syncLogic).isEqualTo(unpacked.resolve("sync/sync.jar"))
    }
}
