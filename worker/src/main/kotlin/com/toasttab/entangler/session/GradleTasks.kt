package com.toasttab.entangler.session

internal fun gradleTasks(command: String): List<String> =
    gradleTaskPaths(command).map { it.substringAfterLast(':') }

internal fun gradleTaskPaths(command: String): List<String> =
    GRADLE.findAll(command.replace(HEREDOC, " $3\n").replace(QUOTED, " quoted ")).flatMap { invocation ->
        val words = invocation.groupValues[1].split(SPACE).filter(String::isNotEmpty)
        if (words.any(ELSEWHERE::contains)) {
            return@flatMap emptyList()
        }
        words.filterIndexed { index, word -> !word.startsWith("-") && words.getOrNull(index - 1) !in OPTIONS_WITH_A_VALUE && TASK.matches(word) }
    }.filterNot { it == "quoted" }.toList()

private val HEREDOC = Regex("""<<-?\s*(['"]?)(\w+)\1([^\n]*)\n.*?\n[ \t]*\2(?=\n|$)""", RegexOption.DOT_MATCHES_ALL)
private val QUOTED = Regex("""'[^']*'|"(?:\\.|[^"\\])*"""")
private val GRADLE =
    Regex(
        """(?:^|[;&|(\n])\s*(?:[A-Za-z_]\w*=\S*\s+)*(?:(?:time|nohup|exec|command|caffeinate(?:\s+-\w+)*|timeout\s+\S+)\s+)*(?:\S*/)?gradlew?(?=\s)([^;&|\n<>()]*)"""
    )
private val SPACE = Regex("""\s+""")
private val TASK = Regex("""[:A-Za-z][:\w.-]*""")
private val OPTIONS_WITH_A_VALUE =
    """
    -x --exclude-task --tests -I --init-script -g --gradle-user-home --max-workers --priority --console --warning-mode
    --project-cache-dir --include-build --configuration --dependency --task
    """.split(SPACE).filter(String::isNotEmpty).toSet()

private val ELSEWHERE = setOf("-p", "--project-dir", "-b", "--build-file", "-c", "--settings-file")
