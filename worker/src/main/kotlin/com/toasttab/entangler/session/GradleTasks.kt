package com.toasttab.entangler.session

private class Word(val text: String, val range: IntRange) {
    val task: String = text.substringAfterLast(':')
}

private class Invocation(val start: Int, val end: Int, val named: List<Word>, val plain: List<Word>)

internal fun gradleTasks(command: String): List<String> =
    invocations(command).flatMap { it.plain }.map { it.task }

internal fun withoutTasks(command: String, leftOut: Set<String>, formats: Set<String>, formatter: String): String? {
    val edits = mutableListOf<Triple<Int, Int, String>>()
    for (invocation in invocations(command)) {
        val gone = invocation.plain.filter { it.task in leftOut || it.task in formats }
        if (gone.isEmpty()) {
            continue
        }
        val formatted = gone.any { it.task in formats }
        if (gone.size < invocation.named.size) {
            gone.forEach { edits += Triple(if (command[it.range.first - 1].isWhitespace()) it.range.first - 1 else it.range.first, it.range.last + 1, "") }
            if (formatted) {
                edits += Triple(invocation.start, invocation.start, "$formatter && ")
            }
        } else {
            val redirected = command.getOrNull(invocation.end + 1)?.let { it in REDIRECTS } == true
            val descriptor = DESCRIPTOR.find(command.substring(invocation.start, invocation.end + 1))?.value.takeIf { redirected }
            edits += Triple(invocation.start, invocation.end + 1, (if (formatted) formatter else "true") + descriptor.orEmpty())
        }
    }
    if (edits.isEmpty()) {
        return null
    }
    val result = StringBuilder(command)
    edits.sortedByDescending { it.first }.forEach { (from, until, text) -> result.replace(from, until, text) }
    return result.toString()
}

private fun invocations(command: String): List<Invocation> {
    val shown = masked(command)
    return GRADLE.findAll(shown).map { match ->
        val arguments = match.groups["arguments"]!!
        val offset = arguments.range.first
        val words = WORD.findAll(arguments.value).map { Word(it.value, (it.range.first + offset)..(it.range.last + offset)) }.toList()
        val texts = words.map { it.text }
        val named =
            texts.indices.filter { !texts[it].startsWith("-") && texts.getOrNull(it - 1) !in OPTIONS_WITH_A_VALUE && !DESCRIPTOR_WORD.matches(texts[it]) }
        val dry = texts.any(DRY_RUN::contains)
        val plain = named.filter { !dry && TASK.matches(texts[it]) && !mayBeAValue(texts, it) && !hasAnOption(texts, it) }
        Invocation(
            start = match.groups["lead"]!!.range.first,
            end = maxOf(arguments.range.last, match.groups["program"]!!.range.last),
            named = named.map(words::get),
            plain = plain.map(words::get),
        )
    }.toList()
}

private fun mayBeAValue(words: List<String>, index: Int): Boolean {
    val before = words.getOrNull(index - 1) ?: return false
    return before.startsWith("-") && before !in FLAGS && '=' !in before && !isProperty(before)
}

private fun hasAnOption(words: List<String>, index: Int): Boolean {
    var next = index + 1
    while (next < words.size && words[next].startsWith("-")) {
        val option = words[next]
        when {
            option in OPTIONS_WITH_A_VALUE -> next += 2
            option in FLAGS || isProperty(option) || option.substringBefore('=', "") in OPTIONS_WITH_A_VALUE -> next += 1
            else -> return true
        }
    }
    return false
}

private fun isProperty(option: String): Boolean =
    option.length > 2 && (option.startsWith("-P") || option.startsWith("-D"))

private fun masked(command: String): String {
    val characters = command.toCharArray()

    fun blank(range: IntRange) {
        range.filter { characters[it] != '\n' }.forEach { characters[it] = BLANK }
    }
    HEREDOC.findAll(command).forEach { blank(it.groups["body"]!!.range) }
    QUOTED.findAll(String(characters)).forEach { blank(it.range) }
    return String(characters)
}

private const val BLANK = '@'
private const val REDIRECTS = "<>"
private val HEREDOC = Regex("""<<-?\s*(['"]?)(\w+)\1[^\n]*\n(?<body>.*?\n[ \t]*\2)(?=\n|$)""", RegexOption.DOT_MATCHES_ALL)
private val QUOTED = Regex("""'[^']*'|"(?:\\.|[^"\\])*"""")
private val GRADLE =
    Regex(
        """(?:^|[;&|(\n])\s*(?<lead>(?:[A-Za-z_]\w*=\S*\s+)*(?:(?:time|nohup|exec|command|caffeinate(?:\s+-\w+)*|timeout\s+\S+)\s+)*)""" +
            """(?<program>(?:\S*/)?gradlew?)(?=\s|$)(?<arguments>[^;&|\n<>()]*)"""
    )
private val WORD = Regex("""\S+""")
private val TASK = Regex("""[:A-Za-z][:\w.-]*""")
private val DESCRIPTOR = Regex("""\s+\d+$""")
private val DESCRIPTOR_WORD = Regex("""\d+""")
private val OPTIONS_WITH_A_VALUE =
    """
    -p --project-dir -x --exclude-task --tests -I --init-script -g --gradle-user-home -b --build-file -c --settings-file
    --max-workers --priority --console --warning-mode --project-cache-dir --include-build --configuration --dependency
    -P --project-prop -D --system-prop
    """.split(Regex("""\s+""")).filter(String::isNotEmpty).toSet()
private val DRY_RUN = setOf("-m", "--dry-run")
private val FLAGS =
    """
    --continue --offline --stacktrace -s --full-stacktrace -S --info -i --debug -d --quiet -q --warn -w --scan --no-scan
    --daemon --no-daemon --parallel --no-parallel --build-cache --no-build-cache --configuration-cache --no-configuration-cache
    --configure-on-demand --no-configure-on-demand --refresh-dependencies -U --rerun-tasks --profile --watch-fs --no-watch-fs
    --no-rebuild -a --problems-report --no-problems-report
    """.split(Regex("""\s+""")).filter(String::isNotEmpty).toSet()
