"""Runs tasks in a real Gradle project, as it is, in agent sessions with and without entangler, in one checkout.

usage: run.py --project <project.json> --stream <name> [--tasks id,...] [--arms off,on] [--repeats 1]
              [--defer-grading | --grade-pending | --grade-only]

The project file names the commit every session starts from, the tasks, the Gradle tasks that grade a change, and the
streams: one checkout, harness and model each. See README.md.

Each session starts from that commit in the stream's checkout, with the repository's own agent instructions, and an empty
harness home that holds only the sign-in, plus entangler's hooks in the `on` arm. The prompt is the task followed by the
project's closing text, the same in both arms. The session cannot push or reach GitHub. Afterwards the change is graded with
the project's own Gradle tasks, each timed. With --defer-grading the change is only saved, and --grade-pending grades the saved
changes later, so that grading does not run beside other sessions.
"""
import argparse
import importlib.util
import json
import os
import re
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))


def load(file):
    """The module in [file], which shares this one's file name and so cannot be imported by it."""
    spec = importlib.util.spec_from_file_location("small_project_evals", file)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


small = load(os.path.join(os.path.dirname(HERE), "run.py"))

TEST = re.compile(r"^\s*@(Test|ParameterizedTest)\b", re.M)
FAILED = re.compile(r"Execution failed for task '([^']+)'")
WITHHELD = ("GH_TOKEN", "GITHUB_TOKEN", "GH_ENTERPRISE_TOKEN")


class Project:
    """A project file, with its paths made absolute against the file's directory."""

    def __init__(self, file):
        self.directory = os.path.dirname(os.path.abspath(file))
        self.settings = json.load(open(file))
        self.base = self.settings["base"]
        self.var = self.path(self.settings.get("var", "var"))
        self.results = os.path.join(self.var, "results.jsonl")
        self.grades = os.path.join(self.var, "grades.jsonl")
        self.tasks = json.load(open(self.path(self.settings["tasks"])))
        self.closing = "\n\n" + self.settings["closing"]
        self.streams = {stream["name"]: stream for stream in self.settings["streams"]}

    def path(self, value):
        return os.path.realpath(os.path.join(self.directory, os.path.expanduser(value)))

    def gradle(self, stream):
        """The environment that points Gradle at the stream's own user home, when it has one."""
        if "gradle_home" not in stream:
            return {}
        return {"GRADLE_USER_HOME": self.path(stream["gradle_home"]), "GRADLE_RO_DEP_CACHE": self.path(self.settings["dependency_cache"])}

    def checks(self, task):
        named = [(name, [form.format(module=module) for module in task["modules"]]) for name, form in self.settings["checks"].items()]
        callers = self.settings.get("callers_compile")
        return named + ([("callers_compile", [callers.format(module=module) for module in task.get("compile", [])])] if callers else [])


def sh(command, cwd, environment, timeout=7200):
    """Runs [command] with its output in a file: a Gradle daemon that outlives the command would keep a pipe open."""
    started = time.time()
    with tempfile.TemporaryFile("w+") as output:
        try:
            code = subprocess.run(command, cwd=cwd, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT, timeout=timeout, env=environment).returncode
        except subprocess.TimeoutExpired:
            code = 124
        output.seek(0)
        return code, output.read(), time.time() - started


def reset(worktree, base):
    for words in (["reset", "--quiet", "--hard", base], ["clean", "--quiet", "-fd"]):
        subprocess.run(["git", "-C", worktree, *words], check=True, capture_output=True)


def sources(worktree, path):
    whole = os.path.join(worktree, path)
    if os.path.isfile(whole):
        return [whole]
    return [os.path.join(directory, name) for directory, _, names in os.walk(whole) for name in names if name.endswith((".kt", ".java"))]


def tests(worktree, task):
    return sum(len(TEST.findall(open(file).read())) for path in task.get("tests", []) for file in sources(worktree, path))


def shape(worktree, task):
    """Whether the change has the form the task asks for: what must be there, what must not, and what must be deleted."""
    def found(path, pattern):
        return any(re.search(pattern, open(file).read()) for file in sources(worktree, path))

    missing = [pattern for path, pattern in task.get("must_match", []) if not found(path, pattern)]
    present = [pattern for path, pattern in task.get("must_not_match", []) if found(path, pattern)]
    kept = [path for path in task.get("must_be_gone", []) if os.path.exists(os.path.join(worktree, path))]
    return {"shape_passes": not (missing or present or kept), "shape_note": {"missing": missing, "present": present, "kept": kept}}


def grade(project, worktree, environment, task, before):
    row = shape(worktree, task)
    row["tests_before"], row["tests_after"] = before, tests(worktree, task)
    changed = subprocess.run(["git", "-C", worktree, "status", "--porcelain", "--untracked-files=all"], capture_output=True, text=True).stdout.splitlines()
    row["files_changed"] = len(changed)
    row["checks"] = {}
    for name, tasks in project.checks(task):
        if not tasks:
            continue
        command = ["./gradlew", "--console=plain", "-q", "--continue", "--no-watch-fs", *tasks]
        code, output, seconds = sh(command, worktree, environment)
        if code != 0 and seconds < 5:
            time.sleep(20)
            code, output, seconds = sh(command, worktree, environment)
        row["checks"][name] = {"passes": code == 0, "seconds": round(seconds, 1), "failed": sorted(set(FAILED.findall(output))), "note": "" if code == 0 else output[-1500:]}
    row["passes"] = row["shape_passes"] and all(check["passes"] for check in row["checks"].values())
    return row


def failing(row):
    return [check for check, result in row["checks"].items() if not result["passes"]] + ([] if row["shape_passes"] else ["shape"])


def spent(project):
    if not os.path.exists(project.results):
        return 0.0
    return sum(json.loads(line).get("cost_usd") or 0 for line in open(project.results))


def grade_pending(project, stream, worktree, environment):
    graded = {json.loads(line)["run"] for line in open(project.grades)} if os.path.exists(project.grades) else set()
    for row in [json.loads(line) for line in open(project.results)] if os.path.exists(project.results) else []:
        if row["run"] in graded or row.get("stream") != stream["name"] or not row.get("deferred"):
            continue
        task = next(task for task in project.tasks if task["id"] == row["task"])
        diff = os.path.join(project.var, "runs", row["run"], "change.diff")
        reset(worktree, project.base)
        applied = subprocess.run(["git", "-C", worktree, "apply", "--binary", "--whitespace=nowarn", diff], capture_output=True, text=True)
        if applied.returncode == 0 or not open(diff).read().strip():
            result = grade(project, worktree, environment, task, row["tests_before"])
        else:
            result = {"passes": False, "apply_error": applied.stderr[-500:], "checks": {}, "shape_passes": False}
        result["run"] = row["run"]
        with open(project.grades, "a") as file:
            file.write(json.dumps(result) + "\n")
        print("graded %-70s %s" % (row["run"], "passes" if result["passes"] else "FAILS " + ",".join(failing(result))), flush=True)
    reset(worktree, project.base)


def session(project, stream, worktree, gradle, task, arm, defer):
    """One session on [task] in [arm], and its row in the results."""
    model, harness = stream["model"], stream["harness"]
    name = "%s-%s-%s-%s-%d" % (task["id"], harness, re.sub(r"[^A-Za-z0-9.]+", "_", model), arm, int(time.time()))
    directory = os.path.join(project.var, "runs", name)
    os.makedirs(os.path.join(directory, "gh"))
    reset(worktree, project.base)
    before = tests(worktree, task)
    environment = {**os.environ, **gradle}
    environment.update({"GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": "remote.origin.pushurl", "GIT_CONFIG_VALUE_0": "/dev/null/pushing-is-off-in-evals", "GH_CONFIG_DIR": os.path.join(directory, "gh")})
    for key in (*WITHHELD, *project.settings.get("withheld_environment", [])):
        environment.pop(key, None)
    source = os.path.expanduser(stream.get("home") or ("~/.claude" if harness == "claude" else "~/.codex"))
    home = os.path.join(directory, "home")
    if harness == "claude":
        small.claude_home(home, source, arm)
        environment["CLAUDE_CONFIG_DIR"] = home
    else:
        small.codex_home(home, source, arm)
        environment["CODEX_HOME"] = home
    given = set(os.listdir(home))
    options = argparse.Namespace(harness=harness, command=stream.get("command"), goal=project.settings.get("goal", True), session_cap=project.settings.get("session_cap", 40))
    words = [word + ",Skill,Agent,TodoWrite" if word.startswith("Bash,Read") else word for word in small.command(options, model, task["prompt"] + project.closing, worktree)]
    if harness == "codex" and project.settings.get("codex_full_access", True):
        at = words.index("workspace-write")
        words = words[:at] + ["danger-full-access"] + words[at + 1:at + 3] + words[at + 7:]
    events, seconds, code, errors = small.session(words, worktree, environment, project.settings.get("timeout", 3600))
    if set(os.listdir(home)) == given:
        sys.exit("the harness left the home it was given untouched, so it ran in another: name its own executable as the stream's command")
    with open(os.path.join(directory, "transcript.jsonl"), "w") as file:
        for at, event in events:
            file.write(json.dumps({"at": round(at, 2), "event": event}) + "\n")
    with open(os.path.join(directory, "change.diff"), "w") as file:
        subprocess.run(["git", "-C", worktree, "add", "--all", "--intent-to-add"], capture_output=True)
        file.write(subprocess.run(["git", "-C", worktree, "diff", "--binary", project.base], capture_output=True, text=True).stdout)
    tokens, reported, turns, shells, gradle_runs = small.usage(harness, events)
    row = {
        "run": name, "stream": stream["name"], "task": task["id"], "level": task["level"], "kind": task.get("kind"), "harness": harness, "model": model, "arm": arm,
        "seconds": round(seconds, 1), "cost_usd": small.priced(model, tokens, reported), "tokens": tokens, "turns": turns,
        "shell_commands": shells, "gradle_runs": len(gradle_runs), "gradle_seconds": round(sum(took for _, took in gradle_runs), 1),
        "gradle_commands": [text[-300:] for text, _ in gradle_runs], "exit": code, "errors": errors if code else "", "ran": turns > 0,
    }
    if defer:
        row.update({"deferred": True, "tests_before": before})
    else:
        row.update(grade(project, worktree, environment, task, before))
    row["entangler"] = small.entangler(events) if arm == "on" else None
    with open(project.results, "a") as file:
        file.write(json.dumps(row) + "\n")
    cost = "$%.2f" % row["cost_usd"] if row["cost_usd"] is not None else "no rate"
    verdict = "to grade" if defer else "passes" if row["passes"] else "FAILS " + ",".join(failing(row))
    print("%-70s %6.0f s  %8s  gradle %d runs %.0f s  %s" % (name, seconds, cost, row["gradle_runs"], row["gradle_seconds"], verdict), flush=True)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", required=True)
    parser.add_argument("--stream", required=True)
    parser.add_argument("--tasks")
    parser.add_argument("--arms", default="off,on")
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--grade-only", action="store_true")
    parser.add_argument("--defer-grading", action="store_true")
    parser.add_argument("--grade-pending", action="store_true")
    arguments = parser.parse_args()
    project = Project(arguments.project)
    stream = project.streams[arguments.stream]
    worktree = os.path.realpath(os.path.expanduser(stream["worktree"]))
    gradle = project.gradle(stream)
    wanted = [task for task in project.tasks if not arguments.tasks or task["id"] in arguments.tasks.split(",")]
    os.makedirs(os.path.join(project.var, "runs"), exist_ok=True)
    if arguments.grade_pending:
        grade_pending(project, stream, worktree, {**os.environ, **gradle})
        return
    if arguments.grade_only:
        for task in wanted:
            reset(worktree, project.base)
            row = grade(project, worktree, {**os.environ, **gradle}, task, tests(worktree, task))
            print(task["id"], {name: (check["passes"], check["seconds"], check["failed"], check["note"][-300:]) for name, check in row["checks"].items()}, flush=True)
        return
    cap = project.settings.get("cap", 1000)
    for _ in range(arguments.repeats):
        for task in wanted:
            for arm in arguments.arms.split(","):
                if spent(project) >= cap:
                    sys.exit("stopped: $%.2f is already spent, and the cap is $%.2f" % (spent(project), cap))
                session(project, stream, worktree, gradle, task, arm, arguments.defer_grading)
    reset(worktree, project.base)


if __name__ == "__main__":
    main()
