"""How agents ask Gradle for the tasks a profile lists, from the shell commands in local Claude Code and Codex transcripts.

Usage: tasks.py <transcript directory>... [--profile <profile json>]

Reports which options those commands carry and how many requests for a task the worker can stand in for. A task given an option
of its own, a word that may be an option's value and every task of a dry run are left to Gradle. Reads commands as
worker/src/main/kotlin/com/toasttab/entangler/session/GradleTasks.kt does; keep the two in step. Prints counts and option words
only, never a command.
"""
import argparse
import collections
import json
import os
import re

HEREDOC = re.compile(r"""<<-?\s*(['"]?)(\w+)\1[^\n]*\n(?P<body>.*?\n[ \t]*\2)(?=\n|$)""", re.S)
QUOTED = re.compile(r"""'[^']*'|"(?:\\.|[^"\\])*\"""")
GRADLE = re.compile(
    r"""(?:^|[;&|(\n])\s*(?P<lead>(?:[A-Za-z_]\w*=\S*\s+)*(?:(?:time|nohup|exec|command|caffeinate(?:\s+-\w+)*|timeout\s+\S+)\s+)*)"""
    r"""(?P<program>(?:\S*/)?gradlew?)(?=\s|$)(?P<arguments>[^;&|\n<>()]*)"""
)
TASK = re.compile(r"[:A-Za-z][:\w.-]*")
WITH_VALUE = set("""
    -p --project-dir -x --exclude-task --tests -I --init-script -g --gradle-user-home -b --build-file -c --settings-file
    --max-workers --priority --console --warning-mode --project-cache-dir --include-build --configuration --dependency
    -P --project-prop -D --system-prop
""".split())
DRY_RUN = {"-m", "--dry-run"}
FLAGS = set("""
    --continue --offline --stacktrace -s --full-stacktrace -S --info -i --debug -d --quiet -q --warn -w --scan --no-scan
    --daemon --no-daemon --parallel --no-parallel --build-cache --no-build-cache --configuration-cache --no-configuration-cache
    --configure-on-demand --no-configure-on-demand --refresh-dependencies -U --rerun-tasks --profile --watch-fs --no-watch-fs
    --no-rebuild -a --problems-report --no-problems-report
""".split())


def masked(command):
    characters = list(command)

    def blank(start, end):
        for index in range(start, end):
            if characters[index] != "\n":
                characters[index] = "@"

    for match in HEREDOC.finditer(command):
        blank(*match.span("body"))
    for match in QUOTED.finditer("".join(characters)):
        blank(*match.span())
    return "".join(characters)


def is_property(option):
    return len(option) > 2 and (option.startswith("-P") or option.startswith("-D"))


def known(option):
    name = option.split("=", 1)[0]
    return option in FLAGS or option in WITH_VALUE or is_property(option) or ("=" in option and name in WITH_VALUE)


def before(words, index):
    """The option before the word at index when it may take that word as its value."""
    if index == 0:
        return None
    word = words[index - 1]
    if word.startswith("-") and word not in FLAGS and "=" not in word and not is_property(word):
        return word
    return None


def own_option(words, index):
    """The first option after the task at index that is not known to be Gradle's own."""
    following = index + 1
    while following < len(words) and words[following].startswith("-"):
        option = words[following]
        if option in WITH_VALUE:
            following += 2
        elif option in FLAGS or is_property(option) or option.split("=", 1)[0] in WITH_VALUE and "=" in option:
            following += 1
        else:
            return option
    return None


def invocations(command):
    for match in GRADLE.finditer(masked(command)):
        words = match.group("arguments").split()
        named = [index for index, word in enumerate(words) if not word.startswith("-") and (index == 0 or words[index - 1] not in WITH_VALUE) and not word.isdigit()]
        yield words, named


def commands_of(path):
    with open(path, errors="replace") as lines:
        for line in lines:
            if "gradle" not in line:
                continue
            try:
                record = json.loads(line)
            except ValueError:
                continue
            message = record.get("message")
            if isinstance(message, dict) and isinstance(message.get("content"), list):
                for block in message["content"]:
                    if isinstance(block, dict) and block.get("type") == "tool_use" and block.get("name") == "Bash":
                        command = (block.get("input") or {}).get("command")
                        if isinstance(command, str):
                            yield "claude", command
            payload = record.get("payload")
            if isinstance(payload, dict) and payload.get("type") in ("function_call", "local_shell_call", "custom_tool_call"):
                arguments = payload.get("arguments")
                try:
                    arguments = json.loads(arguments) if isinstance(arguments, str) else arguments
                except ValueError:
                    arguments = None
                if isinstance(arguments, dict):
                    command = arguments.get("command") or arguments.get("cmd")
                    if isinstance(command, list):
                        command = command[-1] if command and isinstance(command[-1], str) else None
                    if isinstance(command, str):
                        yield "codex", command


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("roots", nargs="+")
    parser.add_argument("--profile", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "profiles", "project.json"))
    arguments = parser.parse_args()
    with open(arguments.profile) as profile:
        covered_names = {name for task in json.load(profile).get("tasks", []) for name in task["names"]}
    files = 0
    totals = collections.Counter()
    options = collections.Counter()
    own = collections.Counter()
    value_of = collections.Counter()
    shapes = collections.Counter()
    tasks = collections.Counter()
    for root in arguments.roots:
        for directory, _, names in os.walk(root):
            for name in names:
                if not name.endswith(".jsonl"):
                    continue
                files += 1
                try:
                    found = list(commands_of(os.path.join(directory, name)))
                except OSError:
                    continue
                for harness, command in found:
                    for words, named in invocations(command):
                        covered = [index for index in named if TASK.fullmatch(words[index]) and words[index].rsplit(":", 1)[-1] in covered_names]
                        if not covered:
                            continue
                        totals[harness + " invocations asking for a covered task"] += 1
                        dry = any(word in DRY_RUN for word in words)
                        present = [word for word in words if word.startswith("-")]
                        unknown = [word for word in present if not known(word)]
                        shapes["no option at all" if not present else "only options of Gradle itself" if not unknown else "an option entangler does not know"] += 1
                        for word in present:
                            options[(word.split("=", 1)[0] if not is_property(word) else word[:2] + "<name>") + ("" if known(word) else "  (not known)")] += 1
                        for index in covered:
                            name_ = words[index].rsplit(":", 1)[-1]
                            totals["covered task words"] += 1
                            taken = before(words, index)
                            carries = own_option(words, index)
                            if dry:
                                own["a dry run"] += 1
                                tasks[name_ + " | left to Gradle"] += 1
                            elif taken:
                                value_of[taken] += 1
                                tasks[name_ + " | left to Gradle"] += 1
                            elif carries:
                                own[carries.split("=", 1)[0]] += 1
                                tasks[name_ + " | left to Gradle"] += 1
                            else:
                                totals["covered task words entangler can stand in for"] += 1
                                tasks[name_ + " | stood in for"] += 1
    print("transcript files read: %d" % files)
    for key, count in sorted(totals.items()):
        print("%6d  %s" % (count, key))
    print("\ninvocations by what options they carry")
    for key, count in shapes.most_common():
        print("%6d  %s" % (count, key))
    print("\noptions on those invocations")
    for key, count in options.most_common(40):
        print("%6d  %s" % (count, key))
    print("\ntask left to Gradle because this follows it")
    for key, count in own.most_common(20):
        print("%6d  %s" % (count, key))
    print("\ntask left to Gradle because it may be the value of this option")
    for key, count in value_of.most_common(20):
        print("%6d  %s" % (count, key))
    print("\nby task")
    for key, count in sorted(tasks.items()):
        print("%6d  %s" % (count, key))


main()
