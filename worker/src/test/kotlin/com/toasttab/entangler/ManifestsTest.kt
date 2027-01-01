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

package com.toasttab.entangler

import com.google.common.truth.Truth.assertThat
import com.toasttab.entangler.analyzer.api.ClassListing
import com.toasttab.entangler.analyzer.api.LintOptions
import com.toasttab.entangler.analyzer.api.ManifestFacts
import com.toasttab.entangler.analyzer.api.ModuleClasspath
import com.toasttab.entangler.analyzer.api.SourceFacts
import com.toasttab.entangler.analyzer.api.SourceKind
import com.toasttab.entangler.analyzer.api.TestFolders
import com.toasttab.entangler.analyzer.lint.LintManifest
import com.toasttab.entangler.analyzer.lint.lintManifest
import com.toasttab.entangler.analyzer.lint.withFacts
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

private const val MERGED_AT = 1_700_000_000_000L
private const val MANIFEST = "app/src/main/AndroidManifest.xml"
private const val MERGED = "app/build/merged/AndroidManifest.xml"
private const val VIBRATE = """<uses-permission android:name="android.permission.VIBRATE"/>"""
private const val CAMERA = """<uses-permission android:name="android.permission.CAMERA"/>"""
private const val LEVELS = """<uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36"/>"""
private const val OPENING = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.app">"""

private fun manifest(holds: String): String =
    """<manifest xmlns:android="http://schemas.android.com/apk/res/android">$holds</manifest>"""

private class Manifests(
    val root: Path,
    val built: Path = root
) {
    val disk = Disk(SPANS, Duration.ZERO, UNUSED, ::monotonic, Instant::now)
    val seen = mutableMapOf<Path, String>()

    fun write(relPath: String, holds: String, at: Long, under: Path = root) {
        val file = under.resolve(relPath)
        file.parent.createDirectories()
        file.writeText(holds)
        Files.setLastModifiedTime(file, FileTime.fromMillis(at))
    }

    fun given(library: Boolean, sources: List<String> = listOf("src/main/AndroidManifest.xml"), android: Boolean = true): LintManifest? {
        val facts = ManifestFacts("com.example.app", "26", "36", built.resolve(MERGED), built, sources)
        val options =
            LintOptions(
                emptyList(),
                warningsAsErrors = false,
                checkTestSources = false,
                severities = emptyMap(),
                ignoreTestSources = false,
                ignoreTestFixtures = false,
            )
        val classpath =
            ModuleClasspath(
                module = "app",
                test = false,
                android = android,
                boot = emptyList(),
                entries = emptyList(),
                friends = emptyList(),
                compileTarget = "android-36",
                manifest = facts.takeIf { android },
                lint = options,
                origin = built.resolve("app/build/model"),
                stamp = "",
                sources = emptyList(),
                compiled = 0,
                uses = listOf("lib"),
                modeled = true,
                checks = emptyList(),
                variant = "debug",
                library = library,
                facts = SourceFacts(SourceKind.MAIN, emptyList(), emptyList(), null, emptyList(), TestFolders.NONE, emptyList()),
                unbuilt = emptyList(),
                stale = emptyList(),
                generates = null,
                classes = ClassListing.of(emptyList(), Instant.EPOCH),
                built = emptyList(),
                resources = emptyList(),
                assumed = null,
            )
        return lintManifest(root, classpath, disk, seen)
    }
}

class ManifestsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `build settings override the manifest package and SDK levels`() {
        val facts = ManifestFacts("com.example.app", "26", "36", null, root, emptyList())

        val filled = withFacts("<manifest package=\"other\"><uses-sdk android:minSdkVersion=\"21\"/>$VIBRATE</manifest>", facts)

        assertThat(filled).isEqualTo("$OPENING$LEVELS$VIBRATE</manifest>\n")
        assertThrows<Exception> { withFacts("<resources/>", facts) }
        assertThrows<Exception> { withFacts("<manifest>", facts) }
    }

    @Test
    fun `uses the library's current manifest or build settings if it has none`() {
        val manifests = Manifests(root)
        manifests.write(MERGED, manifest(CAMERA), MERGED_AT)
        val without = manifests.given(library = true)!!
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT + 1_000)

        val given = manifests.given(library = true)!!

        assertThat(without.text).isEqualTo("$OPENING$LEVELS</manifest>\n")
        assertThat(without.unsure).isNull()
        assertThat(given.text).isEqualTo("$OPENING$LEVELS$VIBRATE</manifest>\n")
        assertThat(given.unsure).isNull()
        assertThat(given.reads).containsExactly(root.resolve(MANIFEST))
    }

    @Test
    fun `marks the merge uncertain if the library manifest is unreadable`() {
        val manifests = Manifests(root)
        manifests.write(MANIFEST, "<manifest>", MERGED_AT)

        assertThat(manifests.given(library = true)!!.unsure).isEqualTo("$MANIFEST cannot be read")
    }

    @Test
    fun `uses the app's merged manifest while all input manifests are unchanged`() {
        val manifests = Manifests(root)
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT - 1_000)
        manifests.write("lib/src/main/AndroidManifest.xml", manifest(CAMERA), MERGED_AT - 1_000)
        manifests.write(MERGED, manifest(VIBRATE + CAMERA), MERGED_AT)

        val given = manifests.given(library = false)!!

        assertThat(given.text).isEqualTo(manifest(VIBRATE + CAMERA))
        assertThat(given.unsure).isNull()
        assertThat(given.reads)
            .containsExactly(root.resolve(MANIFEST), root.resolve("lib/src/main/AndroidManifest.xml"), root.resolve(MERGED))
            .inOrder()
    }

    @Test
    fun `marks the app merge uncertain if the app or a dependency has a newer manifest`() {
        val own = Manifests(root.resolve("own"))
        own.write(MERGED, manifest(""), MERGED_AT)
        own.write(MANIFEST, manifest(VIBRATE), MERGED_AT + 1_000)
        val used = Manifests(root.resolve("used"))
        used.write(MERGED, manifest(""), MERGED_AT)
        used.write("lib/src/main/AndroidManifest.xml", manifest(CAMERA), MERGED_AT + 1_000)

        assertThat(own.given(library = false)!!.unsure).isEqualTo("$MANIFEST has changed since a build merged it")
        assertThat(own.given(library = false)!!.text).isEqualTo(manifest(""))
        assertThat(used.given(library = false)!!.unsure).isEqualTo("lib/src/main/AndroidManifest.xml has changed since a build merged it")
    }

    @Test
    fun `rewriting a manifest with identical content leaves the merged manifest valid`() {
        val manifests = Manifests(root)
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT - 1_000)
        manifests.write(MERGED, manifest(VIBRATE), MERGED_AT)
        val merged = manifests.given(library = false)!!
        manifests.write(MANIFEST, manifest(CAMERA), MERGED_AT + 1_000)
        val changed = manifests.given(library = false)!!
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT + 2_000)

        val restored = manifests.given(library = false)!!

        assertThat(merged.unsure).isNull()
        assertThat(changed.unsure).isEqualTo("$MANIFEST has changed since a build merged it")
        assertThat(restored.unsure).isNull()
    }

    @Test
    fun `marks another checkout's merge uncertain if the local manifest differs`() {
        val same = Manifests(root.resolve("same"), root.resolve("built"))
        val other = Manifests(root.resolve("other"), root.resolve("built"))
        same.write(MANIFEST, manifest(VIBRATE), MERGED_AT - 1_000, same.built)
        same.write(MERGED, manifest(VIBRATE), MERGED_AT, same.built)
        same.write(MANIFEST, manifest(VIBRATE), MERGED_AT + 1_000)
        other.write(MANIFEST, manifest(CAMERA), MERGED_AT - 1_000)

        assertThat(same.given(library = false)!!.unsure).isNull()
        assertThat(other.given(library = false)!!.unsure).isEqualTo("$MANIFEST has changed since a build merged it")
    }

    @Test
    fun `uses the main manifest but flags uncertainty for apps without a merge or libraries with several`() {
        val manifests = Manifests(root)
        manifests.write(MANIFEST, manifest(VIBRATE), MERGED_AT)
        manifests.write("app/src/debug/AndroidManifest.xml", manifest(CAMERA), MERGED_AT)

        val application = manifests.given(library = false)!!
        val several = manifests.given(library = true, sources = listOf("src/main/AndroidManifest.xml", "src/debug/AndroidManifest.xml"))!!

        assertThat(application.text).isEqualTo("$OPENING$LEVELS$VIBRATE</manifest>\n")
        assertThat(application.unsure).isEqualTo("no build has merged the manifests of app")
        assertThat(several.unsure).isEqualTo("no build has merged the manifests of app")
    }

    @Test
    fun `non-Android modules have no manifest`() {
        assertThat(Manifests(root).given(library = true, android = false)).isNull()
    }
}
