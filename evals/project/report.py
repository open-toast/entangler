"""Tables from a project's results: per model and level with and without entangler, the graded checks, and each step.

usage: report.py --project <project.json>
"""
import argparse
import collections
import json
import os
import re
import statistics
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from run import Project, small  # noqa: E402

LEVELS = ["easy", "medium", "heavy"]
ARMS = [("on", "with"), ("off", "without")]
STATIC = re.compile(r"gradlew?\b[^;&|\n]*?[:\s{,](detekt\w*|\w*[lL]int\w*|spotless\w*|formatKotlin)\b")


def short(model):
    return re.split(r"claude-|gpt-", model)[-1]


def middle(group, key):
    return statistics.median(key(row) for row in group) if group else None


def number(value, form):
    return "n/a" if value is None else form % value


def tokens(row):
    return sum(row["tokens"].values())


def uncached(row):
    return row["tokens"]["input"] + row["tokens"].get("cache_write", 0) + row["tokens"]["output"]


def started(row):
    return int(row["run"].rsplit("-", 1)[1])


def table(header, lines):
    print("| " + " | ".join(header) + " |")
    print("|" + "---|" * len(header))
    for line in lines:
        print("| " + " | ".join(str(cell) for cell in line) + " |")
    print()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--project", required=True)
    project = Project(parser.parse_args().project)
    rows = [row for row in map(json.loads, open(project.results)) if row.get("ran", True) and row["turns"]]
    graded = {grade["run"]: grade for grade in map(json.loads, open(project.grades))} if os.path.exists(project.grades) else {}
    for row in rows:
        known = graded.get(row["run"], {})
        row.update(known)
        row["graded"] = "passes" in row
        row.setdefault("passes", False)
        row.setdefault("checks", {})
        row.setdefault("shape_passes", False)

    def baselined(row):
        """Whether the session added to a lint or detekt baseline, which hides a finding instead of fixing it."""
        diff = os.path.join(project.var, "runs", row["run"], "change.diff")
        if not os.path.exists(diff):
            return False
        added, inside = False, False
        for line in open(diff, errors="replace"):
            if line.startswith("diff --git"):
                inside = "baseline" in line.lower()
            elif inside and line.startswith("+") and not line.startswith("+++") and line[1:].strip():
                added = True
        return added

    def static(row):
        """The session's Gradle commands that asked for a static-analysis task, each with how long it ran, from the transcript."""
        if "static" not in row:
            file = os.path.join(project.var, "runs", row["run"], "transcript.jsonl")
            events = [(line["at"], line["event"]) for line in map(json.loads, open(file))] if os.path.exists(file) else []
            row["static"] = [(text, took) for text, took in small.usage(row["harness"], events)[4] if STATIC.search(text)]
        return row["static"]

    def clean(group):
        return "%d of %d" % (sum(row["passes"] and not baselined(row) for row in group), sum(row["graded"] for row in group))

    cells = collections.defaultdict(list)
    for row in rows:
        cells[(row["model"], row["level"], row["arm"])].append(row)
    models = sorted({row["model"] for row in rows})

    print("Per model and level, median session, with / without entangler:\n")
    lines = []
    for model in models:
        for level in LEVELS:
            pair = [cells[(model, level, arm)] for arm, _ in ARMS]
            if not any(pair):
                continue

            def both(key, form):
                return " / ".join(number(middle(group, key), form) for group in pair)

            lines.append([
                short(model), level, both(lambda row: row["cost_usd"], "$%.2f"), both(lambda row: row["seconds"] / 60, "%.1f min"),
                both(lambda row: row["gradle_seconds"] / 60, "%.1f min"), both(lambda row: row["gradle_runs"], "%.0f"),
                both(lambda row: len(static(row)), "%.0f"), both(lambda row: sum(took for _, took in static(row)) / 60, "%.1f min"),
                both(lambda row: tokens(row) / 1e6, "%.2f M"), both(lambda row: uncached(row) / 1e3, "%.0f k"),
                " / ".join(clean(group) for group in pair), " / ".join("%d" % sum(baselined(row) for row in group) for group in pair),
            ])
    table(
        [
            "Model", "Level", "Cost", "Runtime", "In Gradle", "Gradle runs", "Static-analysis Gradle runs", "Time in them", "Tokens", "Uncached tokens",
            "Passes every check", "Added to a baseline",
        ],
        lines,
    )

    print("Which graded check failed, sessions with / without entangler:\n")
    names = ["shape"] + sorted({name for row in rows for name in row["checks"]})
    lines = []
    for arm, label in ARMS:
        mine = [row for row in rows if row["arm"] == arm and row["graded"]]
        failed = [sum(1 for row in mine if (not row["shape_passes"] if name == "shape" else name in row["checks"] and not row["checks"][name]["passes"])) for name in names]
        lines.append([label, len(mine)] + failed)
    table(["Entangler", "Graded sessions"] + names, lines)

    print("What entangler did in its sessions, median per session:\n")
    lines = []
    for model in models:
        for level in LEVELS:
            group = [row for row in cells[(model, level, "on")] if row.get("entangler")]
            if group:
                def inside(key):
                    return middle(group, lambda row: row["entangler"][key])

                lines.append([
                    short(model), level, "%.1f s" % inside("hook_seconds"), "%.0f (%.0f)" % (inside("analyses"), inside("analyses_cached")),
                    "%.0f" % inside("findings_told"), "%.0f" % inside("stops_held"),
                ])
    table(["Model", "Level", "In hooks", "Analyses (from memory)", "Findings told", "Turns held"], lines)

    print("Each step, all streams at once:\n")
    log = os.path.join(project.var, "steps.log")
    begun = {}
    for line in open(log) if os.path.exists(log) else []:
        at, _, step, arm, edge, task = line.split()[:6]
        if edge == "start":
            begun[int(step)] = (arm, task, int(at))
    samples = os.path.join(project.var, "load.log")
    load = [(int(line.split()[0]), float(line.split()[1])) for line in open(samples)] if os.path.exists(samples) else []
    lines = []
    for step, (arm, task, at) in sorted(begun.items()):
        again = [other for number, (other_arm, other_task, other) in begun.items() if number > step and (other_arm, other_task) == (arm, task)]
        until = min(again, default=float("inf"))
        inside = [row for row in rows if row["arm"] == arm and row["task"] == task and at <= started(row) < until]
        if not inside:
            continue
        ended = max(started(row) + row["seconds"] for row in inside)
        during = [value for moment, value in load if at <= moment <= ended]
        lines.append([
            step, task, dict(ARMS)[arm], len(inside), "%.1f min" % ((ended - at) / 60), "%.0f min" % (sum(row["seconds"] for row in inside) / 60),
            "%.0f min" % (sum(row["gradle_seconds"] for row in inside) / 60), "$%.2f" % sum(row["cost_usd"] or 0 for row in inside),
            number(statistics.mean(during) if during else None, "%.0f"), clean(inside),
        ])
    table(["Step", "Task", "Entangler", "Sessions", "Wall time", "Summed session time", "Summed Gradle time", "Cost", "Mean load", "Passes every check"], lines)

    print("%d sessions, $%.2f in all." % (len(rows), sum(row["cost_usd"] or 0 for row in rows)))


if __name__ == "__main__":
    main()
