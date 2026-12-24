package com.toasttab.entangler.session

internal fun gradleTasks(command: String): List<String> =
    GRADLE.findAll(command).flatMap { invocation ->
        val words = WORD.findAll(invocation.groupValues[1]).map { it.value }.toList()
        words.filterIndexed { index, word -> !word.startsWith("-") && words.getOrNull(index - 1) !in OPTIONS_WITH_A_VALUE && TASK.matches(word) }
    }.map { it.substringAfterLast(':') }.toList()

private val GRADLE = Regex("""(?:^|[\s;&|(/])gradlew?(?=\s)([^;&|\n<>]*)""")
private val WORD = Regex("""'[^']*'|"[^"]*"|\S+""")
private val TASK = Regex("""[:A-Za-z][:\w.-]*""")
private val OPTIONS_WITH_A_VALUE =
    """
    -p --project-dir -x --exclude-task --tests -I --init-script -g --gradle-user-home -b --build-file -c --settings-file
    --max-workers --priority --console --warning-mode --project-cache-dir --include-build --configuration --dependency
    """.split(Regex("""\s+""")).filter(String::isNotEmpty).toSet()
