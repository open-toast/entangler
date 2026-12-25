"""How often agents ask Gradle for the tasks a synced model lists, from the shell commands in local Claude Code and Codex transcripts.

Usage: tasks.py <transcript directory>... [--model <model json>]

The model defaults to the newest one under var/sync for a root build. The tasks are those that only repeat analyzers.

Counts commands and task names by harness and task. Finds Gradle invocations as
worker/src/main/kotlin/com/toasttab/entangler/session/GradleTasks.kt does. Prints counts only, never a command.
"""
import argparse
import collections
import glob
import json
import os
import re

HEREDOC = re.compile(r"""<<-?\s*(['"]?)(\w+)\1([^\n]*)\n.*?\n[ \t]*\2(?=\n|$)""", re.S)
QUOTED = re.compile(r"""'[^']*'|"(?:\\.|[^"\\])*\"""")
GRADLE = re.compile(
    r"""(?:^|[;&|(\n])\s*(?:[A-Za-z_]\w*=\S*\s+)*(?:(?:time|nohup|exec|command|caffeinate(?:\s+-\w+)*|timeout\s+\S+)\s+)*"""
    r"""(?:\S*/)?gradlew?(?=\s)([^;&|\n<>()]*)"""
)
TASK = re.compile(r"[:A-Za-z][:\w.-]*")
WITH_VALUE = set("""
    -p --project-dir -x --exclude-task --tests -I --init-script -g --gradle-user-home -b --build-file -c --settings-file
    --max-workers --priority --console --warning-mode --project-cache-dir --include-build --configuration --dependency
""".split())


def gradle_tasks(command):
    shown = QUOTED.sub(" quoted ", HEREDOC.sub(lambda match: " %s\n" % match.group(3), command))
    for invocation in GRADLE.finditer(shown):
        words = invocation.group(1).split()
        yield [
            word.rsplit(":", 1)[-1]
            for index, word in enumerate(words)
            if not word.startswith("-") and (index == 0 or words[index - 1] not in WITH_VALUE) and TASK.fullmatch(word) and word != "quoted"
        ]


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
    parser.add_argument("--model")
    arguments = parser.parse_args()
    models = glob.glob(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "var", "sync", "*", "root", "*.json"))
    with open(arguments.model or max(models, key=os.path.getmtime)) as model:
        projects = json.load(model)["projects"]
    listed = {name for project in projects for name in project["tasks"]} - {name for project in projects for name in project["umbrellas"]}
    files = 0
    asking = collections.Counter()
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
                    asked = [task for invocation in gradle_tasks(command) for task in invocation if task in listed]
                    if asked:
                        asking[harness] += 1
                        tasks.update(asked)
    print("transcript files read: %d" % files)
    for harness, count in sorted(asking.items()):
        print("%6d  %s commands asking Gradle for a task the model lists" % (count, harness))
    for task, count in tasks.most_common():
        print("%6d  %s" % (count, task))


main()
