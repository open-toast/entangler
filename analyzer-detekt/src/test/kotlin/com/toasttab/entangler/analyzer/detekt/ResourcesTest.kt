/*
 * Copyright (c) 2026 Toast, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.toasttab.entangler.analyzer.detekt

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.ResourceClass
import com.toasttab.entangler.analyzer.api.Unbuilt
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.outputStream
import kotlin.io.path.writeText

private const val GENERATED = 1_700_000_000_000L
private const val TASK = ":app:generateReleaseRFile"
private const val STRINGS = "app/src/main/res/values/strings.xml"

private fun unresolved(name: String): String =
    "Unresolved reference '$name'."

private class Resources(
    base: Path,
    vararg fields: String
) {
    val root: Path = base.createDirectories().toRealPath()
    val directory: Path = root.resolve("app/src/main/res")
    val jar: Path = root.resolve("app/build/r/release/R.jar")
    val set = Unbuilt("app", "release resource class", listOf(directory), TASK, "")
    val generated = ResourceClass(set, jar)

    init {
        jar.parent.createDirectories()
        ZipOutputStream(jar.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("app/R\$string.class"))
            zip.write(classFile(*fields))
            zip.putNextEntry(ZipEntry("app/Other.class"))
            zip.write(classFile("elsewhere"))
        }
        Files.setLastModifiedTime(jar, FileTime.fromMillis(GENERATED))
    }

    fun file(relPath: String, text: String, written: Long = GENERATED + 1_000): Path =
        root.resolve(relPath).also {
            it.parent.createDirectories()
            it.writeText(text)
            Files.setLastModifiedTime(it, FileTime.fromMillis(written))
        }

    fun behind(vararg names: String): List<Unbuilt> =
        resourcesBehind(root, names.map(::unresolved), listOf(generated))
}

private fun classFile(vararg names: String): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use { out ->
        out.writeInt(0xCAFEBABE.toInt())
        out.writeInt(61)
        out.writeShort(names.size + 6)
        out.writeByte(5)
        out.writeLong(7)
        out.writeByte(7)
        out.writeShort(1)
        out.writeByte(15)
        out.writeByte(1)
        out.writeShort(1)
        out.writeByte(12)
        out.writeShort(1)
        out.writeShort(1)
        names.forEach {
            out.writeByte(1)
            out.writeUTF(it)
        }
    }
    return bytes.toByteArray()
}

class ResourcesTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `flags a stale resource class if a newer values file declares a name missing from the jar`() {
        val resources = Resources(temporary, "app_name")
        resources.file(STRINGS, """<resources><string name="app_name">App</string><string name="sent.ok">Sent</string></resources>""")

        assertThat(resources.behind("missing", "sent_ok")).containsExactly(resources.set.copy(behind = "$STRINGS, which declares sent_ok"))
    }

    @Test
    fun `does not flag stale resources for names in the jar, older files or undeclared names`() {
        val resources = Resources(temporary, "app_name", "early")
        resources.file(STRINGS, """<resources><string name="app_name">App</string></resources>""")
        resources.file(
            "app/src/main/res/values-fr/strings.xml",
            """<resources><string name="early">Tot</string><string name="old">Vieux</string></resources>""",
            GENERATED - 1_000
        )

        assertThat(resources.behind("app_name")).isEmpty()
        assertThat(resources.behind("old")).isEmpty()
        assertThat(resources.behind("typo")).isEmpty()
        assertThat(resourcesBehind(resources.root, listOf("Type mismatch."), listOf(resources.generated))).isEmpty()
    }

    @Test
    fun `ignores fields of other classes in the resource jar`() {
        val resources = Resources(temporary)
        resources.file(STRINGS, """<resources><string name="elsewhere">There</string></resources>""")

        assertThat(resources.behind("elsewhere")).hasSize(1)
    }

    @Test
    fun `does not flag stale resources if the jar is missing or unreadable`() {
        val gone = Resources(temporary.resolve("gone"))
        gone.file(STRINGS, """<resources><string name="sent">Sent</string></resources>""")
        Files.delete(gone.jar)
        val broken = Resources(temporary.resolve("broken"))
        broken.file(STRINGS, """<resources><string name="sent">Sent</string></resources>""")
        broken.jar.writeText("not a jar")
        Files.setLastModifiedTime(broken.jar, FileTime.fromMillis(GENERATED))

        assertThat(gone.behind("sent")).isEmpty()
        assertThat(broken.behind("sent")).hasSize(1)
    }

    @Test
    fun `a file outside values declares its own name and the ids it defines`() {
        val resources = Resources(temporary)
        val layout =
            resources.file(
                "app/src/main/res/layout-land/order_row.xml",
                """<View android:id="@+id/row.total"/><View android:id="@id/known"/>"""
            )
        val image = resources.file("app/src/main/res/drawable/ic_sent.9.png", "")

        assertThat(resourceNames(layout)).containsExactly("order_row", "row_total")
        assertThat(resourceNames(image)).containsExactly("ic_sent")
        assertThat(
            resources.behind("ic_sent")
        ).containsExactly(resources.set.copy(behind = "app/src/main/res/drawable/ic_sent.9.png, which declares ic_sent"))
    }

    @Test
    fun `values files declare element names and styleable attributes by styleable name but no file name`() {
        val resources = Resources(temporary)
        val values =
            resources.file(
                "app/src/main/res/values/attrs.xml",
                """<resources>
                    <declare-styleable name="Badge"><attr name="tint" format="color"/><attr name="android:text"/></declare-styleable>
                    <item type="id" name="badge_root"/>
                    <style name="Badge.Small" parent="Badge"/>
                </resources>"""
            )

        assertThat(resourceNames(values))
            .containsExactly("Badge", "tint", "android_text", "Badge_tint", "Badge_android_text", "badge_root", "Badge_Small")
    }

    @Test
    fun `reports each resource class once for the first name in error order`() {
        val resources = Resources(temporary)
        resources.file(STRINGS, """<resources><string name="first">1</string><string name="second">2</string></resources>""")
        val other =
            ResourceClass(resources.set.copy(module = "lib", sources = listOf(resources.root.resolve("lib/src/main/res"))), resources.jar)

        val behind = resourcesBehind(resources.root, listOf(unresolved("second"), unresolved("first")), listOf(resources.generated, other))

        assertThat(behind).containsExactly(resources.set.copy(behind = "$STRINGS, which declares second"))
    }
}
