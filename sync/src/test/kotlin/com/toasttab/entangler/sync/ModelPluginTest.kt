package com.toasttab.entangler.sync

import com.google.common.truth.Truth.assertThat
import org.gradle.api.Project
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class ModelPluginTest {
    private val checkout = Checkout()
    private val out = Files.createTempDirectory("reported").toRealPath().toFile()

    init {
        System.setProperty("entangler.root", checkout.root.path)
        System.setProperty("entangler.out", out.path)
    }

    @AfterEach
    fun forget() {
        System.clearProperty("entangler.root")
        System.clearProperty("entangler.out")
    }

    private fun task(project: Project): ModelTask {
        Register().execute(project)
        return project.tasks.named(TASK, ModelTask::class.java).get()
    }

    @Test
    fun `each project's task writes its report under the project path`() {
        val other = task(checkout.child("other"))
        val root = task(checkout.project)

        other.write()
        root.write()

        assertThat(root.target.get().asFile).isEqualTo(File(out, "%.json"))
        assertThat(other.target.get().asFile).isEqualTo(File(out, "%other.json"))
        assertThat(parsed(File(out, "%.json").readText())["path"]).isEqualTo(":")
        assertThat(parsed(File(out, "%other.json").readText())["dir"]).isEqualTo("other")
        assertThat(File(out, "states").list()).isEmpty()
    }

    @Test
    fun `only the first project to reference a step writes it`() {
        val task = task(checkout.project)
        task.states.set(mapOf("kept" to "from this project", "new" to "also from this project"))
        File(out, "states").mkdirs()
        File(out, "states/kept.json").writeText("from an earlier project")

        task.write()

        assertThat(File(out, "states/kept.json").readText()).isEqualTo("from an earlier project")
        assertThat(File(out, "states/new.json").readText()).isEqualTo("also from this project")
    }
}
