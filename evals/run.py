"""Runs coding tasks on the to-do app in real agent sessions, with and without entangler, and records what each cost.

usage: evals/run.py --harness claude|codex --model <name>... [--tasks id,...] [--levels easy,medium,heavy] [--arms on,off] [--repeats 1]
                    [--home <harness home to take the sign-in from>] [--command <executable>] [--cap 1000] [--timeout 2700]

Each session gets a fresh copy of regression/todo as its own git repository, already built, and an empty harness home: no
agent instructions, memories, skills or settings beyond the sign-in, and entangler's hooks in the `on` arm only. Both arms get
the same prompt, which names no analyzer. Afterwards the copy is graded: `./gradlew check`, the task's acceptance test, which
the agent never saw, the tests it added, and what entangler finds in the files it changed. One JSON line per session goes to
evals/var/results.jsonl, and evals/report.py makes the table.

Sessions cost model usage. The run stops before a session that would start with --cap dollars already spent in this file.
"""
import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import time

HOME = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
EVALS = os.path.join(HOME, "evals")
VAR = os.path.join(EVALS, "var")
TEMPLATE = os.path.join(VAR, "template")
RESULTS = os.path.join(VAR, "results.jsonl")
FIXTURE = os.path.join(HOME, "regression", "todo")
GOAL_LIMIT = 8000
LAUNCHER = os.path.expanduser("~/.entangler/bin/entangle")
DONE = "The task is implemented as described, with unit tests for what was added, and `./gradlew check` passes."
CLOSING = "\n\nWrite unit tests for what you add. The work is done when `./gradlew check` passes."
SIGN_IN = ("env", "apiKeyHelper", "awsAuthRefresh", "awsCredentialExport")
TEST = re.compile(r"^\s*@Test\b", re.M)
FAILED = re.compile(r"Execution failed for task '([^']+)'")


def sh(command, cwd, timeout=3600):
    started = time.time()
    run = subprocess.run(command, cwd=cwd, capture_output=True, text=True, timeout=timeout)
    return run.returncode, run.stdout + run.stderr, time.time() - started


def git(directory, *words):
    return subprocess.run(["git", "-C", directory, "-c", "user.name=eval", "-c", "user.email=eval@example.com", *words], capture_output=True, text=True, check=True).stdout


def template():
    """A built copy of the to-do app, made once and copied for every session."""
    if os.path.exists(os.path.join(TEMPLATE, ".git")):
        return
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or os.path.expanduser("~/Library/Android/sdk")
    if not os.path.isdir(sdk):
        sys.exit("the to-do app is an Android app: set ANDROID_HOME to an Android SDK")
    shutil.rmtree(TEMPLATE, ignore_errors=True)
    shutil.copytree(FIXTURE, TEMPLATE, ignore=shutil.ignore_patterns("build", ".gradle", ".kotlin", "local.properties"))
    with open(os.path.join(TEMPLATE, "local.properties"), "w") as file:
        file.write("sdk.dir=%s\n" % sdk)
    git(TEMPLATE, "init", "--quiet", "--initial-branch", "main")
    git(TEMPLATE, "add", "--all")
    git(TEMPLATE, "commit", "--quiet", "--message", "The to-do app")
    git(TEMPLATE, "update-ref", "refs/remotes/origin/main", "HEAD")
    git(TEMPLATE, "symbolic-ref", "refs/remotes/origin/HEAD", "refs/remotes/origin/main")
    code, output, _ = sh(["./gradlew", "--console=plain", "-q", "check"], TEMPLATE)
    if code != 0:
        sys.exit("the to-do app does not pass its own check:\n" + output[-2000:])


def claude_home(directory, source, arm):
    """An empty Claude Code home with the sign-in of [source], and entangler's hooks when the arm is on."""
    theirs = json.load(open(os.path.join(source, "settings.json")))
    settings = {key: theirs[key] for key in SIGN_IN if key in theirs}
    if arm == "on":
        hooks = {}
        for event, groups in theirs.get("hooks", {}).items():
            ours = [group for group in groups if "entangle" in json.dumps(group) or "/hook/claude" in json.dumps(group)]
            if ours:
                hooks[event] = ours
        if not hooks:
            sys.exit("%s has no entangler hooks: install entangler first" % source)
        settings["hooks"] = hooks
    os.makedirs(directory)
    with open(os.path.join(directory, "settings.json"), "w") as file:
        json.dump(settings, file)


def codex_home(directory, source, arm):
    """
    An empty Codex home with the sign-in and model providers of [source]. When the arm is on it also gets entangler's hooks and
    server, with the trust [source] already records for those same hooks, since Codex runs no hook it was not told to trust.
    """
    os.makedirs(directory)
    for name in os.listdir(source):
        if name == "auth.json" or name.startswith("model_catalog"):
            shutil.copy(os.path.join(source, name), directory)
    kept, keeping = [], False
    hooks = os.path.join(source, "hooks.json")
    for line in open(os.path.join(source, "config.toml")).read().split("\n"):
        if line.startswith("["):
            section = line.strip("[]")
            ours = arm == "on" and (section.startswith("mcp_servers.entangler") or section.startswith('hooks.state."%s:' % hooks) or section == "hooks.state")
            keeping = section.startswith("model_providers") or ours
        if keeping and not line.startswith("#"):
            kept.append(line.replace(hooks, os.path.join(directory, "hooks.json")))
    preamble = [line for line in open(os.path.join(source, "config.toml")).read().split("\n") if line.startswith(("model_provider =", "model_catalog_json =", "service_tier ="))]
    if arm == "on":
        shutil.copy(hooks, directory)
    with open(os.path.join(directory, "config.toml"), "w") as file:
        file.write("\n".join(line.replace(source, directory) if line.startswith("model_catalog_json") else line for line in preamble) + "\n" + "\n".join(line for line in kept if line not in preamble) + "\n")


def command(arguments, model, prompt, repo):
    if arguments.harness == "claude":
        goal = arguments.goal and len(prompt) <= GOAL_LIMIT
        words = [arguments.command or "claude", "-p", "/goal " + prompt if goal else prompt, "--model", model, "--strict-mcp-config"]
        words += ["--allowedTools", "Bash,Read,Edit,Write,MultiEdit,Glob,Grep", "--output-format", "stream-json", "--verbose"]
        return words + ["--no-session-persistence", "--max-budget-usd", str(arguments.session_cap)]
    roots = json.dumps([os.path.expanduser("~/.gradle"), os.path.expanduser("~/.android"), os.path.expanduser("~/.kotlin")])
    words = [arguments.command or "codex", "exec", "--json", "--ephemeral", "--skip-git-repo-check", "-s", "workspace-write", "-m", model]
    words += ["-c", "sandbox_workspace_write.network_access=true", "-c", "sandbox_workspace_write.writable_roots=%s" % roots]
    return words + ["-C", repo, prompt]


def session(words, repo, environment, timeout):
    """Runs the agent and reads what it prints as it comes, so that each tool call can be timed."""
    started = time.time()
    process = subprocess.Popen(words, cwd=repo, env=environment, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    events = []
    try:
        for line in process.stdout:
            try:
                events.append((time.time() - started, json.loads(line)))
            except ValueError:
                pass
            if time.time() - started > timeout:
                process.kill()
                break
        process.wait(timeout=60)
    except subprocess.TimeoutExpired:
        process.kill()
    return events, time.time() - started, process.returncode, process.stderr.read()[-800:]


def usage(harness, events):
    """Tokens, the cost the harness reports when it reports one, and each shell command with how long it ran."""
    tokens = {"input": 0, "cached_input": 0, "cache_write": 0, "output": 0}
    cost, turns, opened, shells, behind = None, 0, {}, [], set()
    for at, event in events:
        kind = event.get("type")
        if harness == "claude":
            if kind == "assistant":
                for block in event["message"].get("content", []):
                    if block.get("type") == "tool_use" and block.get("name") == "Bash":
                        opened[block["id"]] = (at, block["input"].get("command", ""))
                        if block["input"].get("run_in_background"):
                            behind.add(block["id"])
            elif kind == "user":
                for block in event["message"].get("content", []) if isinstance(event["message"].get("content"), list) else []:
                    if block.get("type") == "tool_result" and block.get("tool_use_id") in opened and block["tool_use_id"] not in behind:
                        began, text = opened.pop(block["tool_use_id"])
                        shells.append((text, at - began))
            elif kind == "system" and event.get("subtype") == "task_notification" and event.get("tool_use_id") in opened:
                began, text = opened.pop(event["tool_use_id"])
                shells.append((text, at - began))
            elif kind == "result":
                spent = list(event.get("modelUsage", {}).values())
                tokens = {
                    "input": sum(model.get("inputTokens", 0) for model in spent), "cached_input": sum(model.get("cacheReadInputTokens", 0) for model in spent),
                    "cache_write": sum(model.get("cacheCreationInputTokens", 0) for model in spent), "output": sum(model.get("outputTokens", 0) for model in spent),
                }
                cost, turns = event.get("total_cost_usd"), turns + event.get("num_turns", 0)
        else:
            item = event.get("item", {})
            if kind == "item.started" and item.get("type") == "command_execution":
                opened[item.get("id")] = (at, item.get("command", ""))
            elif kind == "item.completed" and item.get("id") in opened:
                began, text = opened.pop(item["id"])
                shells.append((text, at - began))
            elif kind == "turn.completed":
                spent = event.get("usage", {})
                turns += 1
                tokens["cached_input"] += spent.get("cached_input_tokens", 0)
                tokens["input"] += spent.get("input_tokens", 0) - spent.get("cached_input_tokens", 0)
                tokens["output"] += spent.get("output_tokens", 0)
    gradle = [(text, seconds) for text, seconds in shells if "gradlew" in text]
    return tokens, cost, turns, len(shells), gradle


def priced(model, tokens, reported):
    """The cost the harness reported, or the tokens at the rates evals/rates.json gives for the model, dollars per million."""
    if reported is not None:
        return reported
    rates = json.load(open(os.path.join(EVALS, "rates.json"))).get(model)
    if not rates:
        return None
    return sum(tokens[kind] * rates.get(kind, 0) for kind in tokens) / 1e6


def grade(repo, task, arm):
    code, output, seconds = sh(["./gradlew", "--console=plain", "-q", "--continue", "check"], repo)
    changed = [line[3:] for line in git(repo, "status", "--porcelain", "--untracked-files=all").splitlines() if line[3:].endswith(".kt")]
    tests = sum(len(TEST.findall(open(os.path.join(repo, path)).read())) for path in changed if "/src/test/" in path and os.path.exists(os.path.join(repo, path)))
    before = sum(len(TEST.findall(git(repo, "show", "HEAD:" + path))) for path in changed if "/src/test/" in path and git(repo, "ls-files", path))
    tests_directory = os.path.join(repo, "core/src/test/kotlin/com/example/todo/core")
    os.makedirs(tests_directory, exist_ok=True)
    for name in task["accept"]:
        shutil.copy(os.path.join(EVALS, "acceptance", name + ".kt"), tests_directory)
    wanted = [word for name in task["accept"] for word in ("--tests", "com.example.todo.core." + name)]
    accepted, said, _ = sh(["./gradlew", "--console=plain", "-q", ":core:test", *wanted], repo)
    for name in task["accept"]:
        os.remove(os.path.join(tests_directory, name + ".kt"))
    found = subprocess.run([LAUNCHER, "check", *[os.path.join(repo, path) for path in changed]], capture_output=True, text=True).stdout if changed else ""
    return {
        "check_passes": code == 0,
        "check_seconds": round(seconds, 1),
        "check_failed_tasks": sorted(set(FAILED.findall(output))),
        "accepted": accepted == 0,
        "acceptance_note": "" if accepted == 0 else said[-600:],
        "files_changed": len(changed),
        "tests_added": tests - before,
        "entangler_findings": sum(1 for line in found.splitlines() if re.match(r"\s{4}\d+:\d+ ", line)),
    }


def entangler(events):
    """What entangler's own event log holds for the session: its time in hooks, its analyses and how many it had in memory."""
    session = next((event.get("session_id") or event.get("thread_id") for _, event in events if event.get("session_id") or event.get("thread_id")), None)
    log = os.path.join(os.path.realpath(os.path.expanduser("~/.entangler")), "var", "log", "events.jsonl")
    mine = [json.loads(line) for line in open(log) if session and session in line] if os.path.exists(log) else []
    analyses = [analysis for event in mine for analysis in event.get("analyses", [])]
    return {
        "hooks": len(mine),
        "hook_seconds": round(sum(event.get("micros", 0) for event in mine) / 1e6, 3),
        "analyses": len(analyses),
        "analyses_cached": sum(1 for analysis in analyses if analysis.get("cached")),
        "analysis_seconds": round(sum(analysis.get("micros", 0) for analysis in analyses if not analysis.get("cached")) / 1e6, 3),
        "findings_told": sum(len(event.get("told", [])) for event in mine),
        "stops_held": sum(1 for event in mine if event.get("blocked")),
    }


def spent():
    if not os.path.exists(RESULTS):
        return 0.0
    return sum(json.loads(line).get("cost_usd") or 0 for line in open(RESULTS))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--harness", choices=("claude", "codex"), required=True)
    parser.add_argument("--model", nargs="+", required=True)
    parser.add_argument("--tasks")
    parser.add_argument("--levels")
    parser.add_argument("--arms", default="on,off")
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--home")
    parser.add_argument("--command")
    parser.add_argument("--cap", type=float, default=1000)
    parser.add_argument("--session-cap", type=float, default=15)
    parser.add_argument("--timeout", type=int, default=2700)
    parser.add_argument("--no-goal", dest="goal", action="store_false")
    arguments = parser.parse_args()
    source = os.path.expanduser(arguments.home or ("~/.claude" if arguments.harness == "claude" else "~/.codex"))
    tasks = [task for task in json.load(open(os.path.join(EVALS, "tasks.json"))) if (not arguments.tasks or task["id"] in arguments.tasks.split(",")) and (not arguments.levels or task["level"] in arguments.levels.split(","))]
    template()
    for repeat in range(arguments.repeats):
        for task in tasks:
            for model in arguments.model:
                for arm in arguments.arms.split(","):
                    if spent() >= arguments.cap:
                        sys.exit("stopped: $%.2f is already spent, and the cap is $%.2f" % (spent(), arguments.cap))
                    name = "%s-%s-%s-%s-%d" % (task["id"], arguments.harness, re.sub(r"[^A-Za-z0-9.]+", "_", model), arm, int(time.time()))
                    directory = os.path.join(VAR, "runs", name)
                    repo = os.path.join(directory, "repo")
                    os.makedirs(directory)
                    subprocess.run(["cp", "-R", TEMPLATE, repo], check=True)
                    subprocess.run(["./gradlew", "--console=plain", "-q", "check"], cwd=repo, check=True, capture_output=True)
                    environment = dict(os.environ)
                    if arguments.harness == "claude":
                        claude_home(os.path.join(directory, "home"), source, arm)
                        environment["CLAUDE_CONFIG_DIR"] = os.path.join(directory, "home")
                    else:
                        codex_home(os.path.join(directory, "home"), source, arm)
                        environment["CODEX_HOME"] = os.path.join(directory, "home")
                    if arm == "on":
                        subprocess.run([LAUNCHER, "sync", repo], capture_output=True)
                    prompt = task["prompt"] + CLOSING
                    given = set(os.listdir(os.path.join(directory, "home")))
                    events, seconds, code, errors = session(command(arguments, model, prompt, repo), repo, environment, arguments.timeout)
                    if set(os.listdir(os.path.join(directory, "home"))) == given:
                        sys.exit("the harness left the home it was given untouched, so it ran in another: name its own executable with --command, not a wrapper that sets a home")
                    with open(os.path.join(directory, "transcript.jsonl"), "w") as file:
                        for at, event in events:
                            file.write(json.dumps({"at": round(at, 2), "event": event}) + "\n")
                    tokens, reported, turns, shells, gradle = usage(arguments.harness, events)
                    row = {
                        "run": name, "task": task["id"], "level": task["level"], "harness": arguments.harness, "model": model, "arm": arm,
                        "seconds": round(seconds, 1), "cost_usd": priced(model, tokens, reported), "tokens": tokens, "turns": turns,
                        "shell_commands": shells, "gradle_runs": len(gradle), "gradle_seconds": round(sum(took for _, took in gradle), 1),
                        "exit": code, "errors": errors if code else "", "ran": turns > 0,
                    }
                    row.update(grade(repo, task, arm))
                    row["entangler"] = entangler(events) if arm == "on" else None
                    with open(RESULTS, "a") as file:
                        file.write(json.dumps(row) + "\n")
                    cost = "$%.2f" % row["cost_usd"] if row["cost_usd"] is not None else "no rate"
                    print("%-52s %6.0f s  %8s  check %-4s accepted %-5s gradle %d runs %.0f s" % (name, seconds, cost, "ok" if row["check_passes"] else "FAIL", row["accepted"], row["gradle_runs"], row["gradle_seconds"]), flush=True)
                    shutil.rmtree(os.path.join(repo, "app", "build"), ignore_errors=True)


if __name__ == "__main__":
    main()
