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

package com.toasttab.entangler.regression

internal object Scratch {
    const val SOURCE_DIRECTORY = "app/src/main/kotlin/com/example/todo"
    const val MODULE = ":app"
    const val PACKAGE = "com.example.todo"
    const val NAME = "EntanglerRegression"
    const val RELATIVE = "$SOURCE_DIRECTORY/$NAME.kt"

    const val PROBLEMS = "package $PACKAGE\n\nclass $NAME {\n    fun now(): Long = java.time.Instant.now().toEpochMilli()\n}\n"
    const val DETEKT_RULE = "UndocumentedPublicClass"
    const val LINT_RULE = "NewApi"

    val TYPED_PROBLEMS = PROBLEMS.replace("}\n", "\n    fun length(text: String): Int = text?.length ?: 0\n}\n")
    const val TYPED_RULE = "UnnecessarySafeCall"
    const val CLEAN =
        "package $PACKAGE\n\n/** Supplies timestamps. */\nclass $NAME {\n" +
            "    /** The current time in milliseconds since the Unix epoch. */\n" +
            "    fun now(): Long = System.currentTimeMillis()\n}\n"
    val UNFORMATTED = CLEAN.replace("fun now(): Long = System.currentTimeMillis()", "fun now( ) : Long   =  System.currentTimeMillis()")

    val CONFLICTED =
        PROBLEMS
            .replace("    fun now", "<<<<<<< HEAD\n    fun now")
            .replace("}\n", "=======\n    fun now(): Long = 0\n>>>>>>> other\n}\n")
    const val LAYOUT_RELATIVE = "app/src/main/res/layout/entangler_regression.xml"

    val LAYOUT_PROBLEMS =
        """
        <?xml version="1.0" encoding="utf-8"?>
        <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="wrap_content"
            android:orientation="horizontal">

            <ImageView
                android:id="@+id/entangler_regression"
                android:layout_width="24dp"
                android:layout_height="24dp" />

            <TextView
                android:id="@+id/entangler_regression"
                android:layout_width="0dp"
                android:layout_height="wrap_content"
                android:layout_weight="1"
                android:text="Planted"
                android:textSize="12dp" />

        </LinearLayout>

        """.trimIndent()
    val LAYOUT_RULES = listOf("ContentDescription", "DuplicateIds", "HardcodedText")

    val LAYOUT_CLEAN =
        """
        <?xml version="1.0" encoding="utf-8"?>
        <Space xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="8dp" />

        """.trimIndent()

    const val WIDE_RELATIVE = "app/src/main/res/layout-land/entangler_regression.xml"

    const val ALONE_RELATIVE = "app/src/main/res/layout-land/entangler_regression_alone.xml"
    const val ALONE_RULE = "MissingDefaultResource"

    const val IDS_RELATIVE = "app/src/main/res/layout/entangler_regression_ids.xml"

    val LAYOUT_IDS =
        """
        <?xml version="1.0" encoding="utf-8"?>
        <RelativeLayout xmlns:android="http://schemas.android.com/apk/res/android"
            android:layout_width="match_parent"
            android:layout_height="wrap_content">

            <Space
                android:layout_width="8dp"
                android:layout_height="8dp"
                android:layout_below="@id/entangler_regression" />

            <Space
                android:layout_width="8dp"
                android:layout_height="8dp"
                android:layout_below="@+id/entangler_regression_absent" />

        </RelativeLayout>

        """.trimIndent()
    val IDS_RULES = listOf("NotSibling", "UnknownId")

    val LAYOUTS =
        mapOf(LAYOUT_RELATIVE to LAYOUT_PROBLEMS, WIDE_RELATIVE to LAYOUT_CLEAN, ALONE_RELATIVE to LAYOUT_CLEAN, IDS_RELATIVE to LAYOUT_IDS)

    val LAYOUT_PLANTED = mapOf(LAYOUT_RELATIVE to LAYOUT_RULES, ALONE_RELATIVE to listOf(ALONE_RULE), IDS_RELATIVE to IDS_RULES)
    const val VARIANT_NAME = NAME + "Variant"
    const val VARIANT_RELATIVE = "$SOURCE_DIRECTORY/$VARIANT_NAME.kt"

    const val VARIANT =
        "package $PACKAGE\n\nimport com.example.todo.debugtools.Probe\n\n/** Names the build. */\nclass $VARIANT_NAME {\n" +
            "    /** What the build calls itself. */\n    fun name(): String = Probe.NAME\n}\n"

    const val VARIANT_TASK = "compileReleaseKotlin"
    const val VARIANT_TOLD = "release"
    const val EDITED_NAME = NAME + "Edited"
    const val EDITED_RELATIVE = "$SOURCE_DIRECTORY/$EDITED_NAME.kt"

    const val ADDED = "\ndependencies {\n    implementation(project(\":labels\"))\n}\n"

    const val EDITED =
        "package $PACKAGE\n\nimport com.example.todo.debugtools.Probe\nimport com.example.todo.labels.Labels\n\n" +
            "/** Names the build. */\nclass $EDITED_NAME {\n" +
            "    /** What the build calls itself. */\n    fun name(): String = Labels.PREFIX + Probe.NAME\n}\n"
    const val REFERENCE_NAME = NAME + "Reference"
    const val REFERENCE_RELATIVE = "$SOURCE_DIRECTORY/$REFERENCE_NAME.kt"

    const val REFERENCE =
        "package $PACKAGE\n\nimport android.content.Context\n\n/** Names a color. */\nclass $REFERENCE_NAME {\n" +
            "    /** The name [context] has for a color. */\n" +
            "    fun name(context: Context): String = context.getString(COLOR)\n}\n\n" +
            "private val COLOR = android.R.color.black\n"
    const val REFERENCE_RULE = "ResourceType"
    const val MANIFEST_NAME = NAME + "Manifest"
    const val MANIFEST_RELATIVE = "$SOURCE_DIRECTORY/$MANIFEST_NAME.kt"

    const val MANIFEST_USES =
        "package $PACKAGE\n\nimport android.app.Notification\nimport android.app.NotificationManager\nimport android.os.Vibrator\n\n" +
            "/** Tells the person. */\nclass $MANIFEST_NAME {\n" +
            "    /** Buzzes [vibrator] briefly. */\n    fun buzz(vibrator: Vibrator) {\n        vibrator.vibrate(BRIEF)\n    }\n\n" +
            "    /** Posts [notification] through [manager]. */\n" +
            "    fun post(manager: NotificationManager, notification: Notification) {\n        manager.notify(1, notification)\n    }\n}\n\n" +
            "private const val BRIEF = 100L\n"
    const val PERMISSION_RULE = "MissingPermission"
    const val APPLICATION_RULE = "NotificationPermission"

    const val MANIFEST_FILE = "app/src/main/AndroidManifest.xml"
    const val PERMISSION = "    <uses-permission android:name=\"android.permission.VIBRATE\" />\n"

    const val SIBLINGS_NAME = NAME + "Siblings"
    const val SIBLINGS_RELATIVE = "$SOURCE_DIRECTORY/$SIBLINGS_NAME.kt"

    const val SIBLINGS =
        "package $PACKAGE\n\nimport android.app.Fragment\n\n/** A screen's base. */\nabstract class ${SIBLINGS_NAME}Base : Fragment()\n\n" +
            "/** A screen that counts. */\nclass $SIBLINGS_NAME(\n    private val count: Int,\n) : ${SIBLINGS_NAME}Base() {\n" +
            "    /** The current time where the platform can tell it. */\n" +
            "    fun now(): Long = if (modern()) java.time.Instant.now().toEpochMilli() + count else 0\n}\n"
    const val SIBLINGS_RULE = "ValidFragment"
    const val GIVEN_NAME = NAME + "Given"
    const val GIVEN_RELATIVE = "$SOURCE_DIRECTORY/$GIVEN_NAME.kt"

    const val GIVEN =
        "package $PACKAGE\n\nimport android.content.Context\nimport android.view.LayoutInflater\nimport android.view.View\n" +
            "import androidx.exifinterface.media.ExifInterface\nimport java.io.InputStream\n\n" +
            "/** Uses what lint reads beside the file. */\nclass $GIVEN_NAME {\n" +
            "    /** How many tasks are left, as [context] words it. */\n" +
            "    fun left(context: Context): String = context.getString(R.string.tasks_left, 1)\n\n" +
            "    /** The details of the picture in [stream]. */\n" +
            "    fun details(stream: InputStream): ExifInterface = ExifInterface(stream, 5)\n\n" +
            "    /** A row of the platform's for [context]. */\n" +
            "    fun row(context: Context): View = LayoutInflater.from(context).inflate(android.R.layout.simple_list_item_1, null)\n}\n"
    val GIVEN_RULES = listOf("StringFormatMatches", "WrongConstant")
    const val LATE_NAME = NAME + "LateTest"
    const val LATE_RELATIVE = "app/src/test/kotlin/com/example/todo/$LATE_NAME.kt"

    const val LATE =
        "package $PACKAGE\n\nimport android.app.Activity\nimport android.view.LayoutInflater\nimport android.view.View\n" +
            "import android.view.ViewGroup\n\n/** Uses the module's resources from a test. */\nclass $LATE_NAME : Activity() {\n" +
            "    /** How many tasks are left. */\n    fun left(): String = getString(R.string.tasks_left, 1)\n\n" +
            "    /** A view the content does not have. */\n    fun absent(): View {\n" +
            "        setContentView(R.layout.entangler_regression)\n" +
            "        return findViewById(R.id.entangler_regression_absent)\n    }\n\n" +
            "    /** A view the row [inflater] makes for [parent] does not have. */\n" +
            "    fun row(inflater: LayoutInflater, parent: ViewGroup): View {\n" +
            "        val row = inflater.inflate(R.layout.entangler_regression, parent, false)\n" +
            "        return row.findViewById(R.id.entangler_regression_absent)\n    }\n}\n"
    const val LATE_RULE = "MissingInflatedId"
    const val FIXTURE_NAME = NAME + "Fixture"
    const val FIXTURE_RELATIVE = "app/src/testFixtures/kotlin/com/example/todo/$FIXTURE_NAME.kt"

    const val FIXTURE =
        "package $PACKAGE\n\n/** Starts a test from no reminders. */\nclass $FIXTURE_NAME {\n" +
            "    /** Forgets what [reminders] counted. */\n    fun fresh(reminders: Reminders) = reminders.reset()\n}\n"
    const val ORIGIN_NAME = NAME + "Origin"
    const val ORIGIN_RELATIVE = "$SOURCE_DIRECTORY/$ORIGIN_NAME.kt"

    const val ORIGIN =
        "package $PACKAGE\n\nimport com.example.todo.core.Task\n\n/** Shows what was typed. */\nclass $ORIGIN_NAME {\n" +
            "    /** The text of the draft written last. */\n    fun draft(): String = Drafts.newest().rawText()\n\n" +
            "    /** The title of [task]. */\n    fun title(task: Task): String = task.rawTitle()\n}\n"
    const val ORIGIN_RULE = "RawCallOutsideSourceSet"
    const val ORIGIN_LINE = 11
    val CHECK_TASKS = listOf("spotlessCheck", "detekt")

    val ANALYZERS = listOf("lint", "detekt-tr", "detekt", "spotless")
    const val FORMAT_TASK = "spotlessApply"
    const val LINT_TASK = "lintDebug"
}
