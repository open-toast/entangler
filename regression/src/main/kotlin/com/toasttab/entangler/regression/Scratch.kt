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
    val CHECK_TASKS = listOf("spotlessCheck", "detekt")

    val ANALYZERS = listOf("lint", "detekt-tr", "detekt", "spotless")
    const val FORMAT_TASK = "spotlessApply"
}
