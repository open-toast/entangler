"""Prints the sessions evals/run.py recorded as a table, and what entangler changed for each task and model.

usage: evals/report.py [evals/var/results.jsonl]
"""
import collections
import json
import os
import statistics
import sys

path = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(os.path.abspath(__file__)), "var", "results.jsonl")
rows = [row for row in map(json.loads, open(path)) if row.get("ran", True) and row["turns"]]
LEVELS = {"easy": 0, "simple": 0, "medium": 1, "complex": 2, "heavy": 3, "part": 4}


def dollars(value):
    return "no rate" if value is None else "$%.2f" % value


cells = collections.defaultdict(list)
for row in rows:
    cells[(LEVELS[row["level"]], row["task"], row["harness"], row["model"], row["arm"])].append(row)

print("| Level | Task | Model | Entangler | Runtime | Cost | Gradle runs | In Gradle | `check` passes | Hidden test passes | Tests added | Sessions |")
print("|---|---|---|---|---|---|---|---|---|---|---|---|")
for (_, task, harness, model, arm), group in sorted(cells.items()):
    costs = [row["cost_usd"] for row in group]
    middle = lambda key: statistics.median(row[key] for row in group)
    print(
        "| %s | %s | %s, %s | %s | %.0f s | %s | %.0f | %.0f s | %d of %d | %d of %d | %.0f | %d |"
        % (
            group[0]["level"], task, harness, model, arm, middle("seconds"), dollars(None if None in costs else statistics.median(costs)), middle("gradle_runs"),
            middle("gradle_seconds"), sum(row["check_passes"] for row in group), len(group), sum(row["accepted"] for row in group), len(group),
            middle("tests_added"), len(group),
        )
    )

print("\nWhat entangler did in the sessions it ran in, and the same task and model without it:\n")
print("| Task | Model | Runtime with / without | Cost with / without | In Gradle with / without | In entangler's hooks | Analyses (from memory) | Findings told | Turns held |")
print("|---|---|---|---|---|---|---|---|---|")
for (level, task, harness, model, arm), group in sorted(cells.items()):
    other = cells.get((level, task, harness, model, "off"))
    if arm != "on" or not other:
        continue
    middle = lambda rows, key: statistics.median(row[key] for row in rows)
    inside = lambda key: statistics.median(row["entangler"][key] for row in group if row.get("entangler"))
    costs = [None if None in [row["cost_usd"] for row in rows] else statistics.median(row["cost_usd"] for row in rows) for rows in (group, other)]
    print(
        "| %s | %s, %s | %.0f / %.0f s | %s / %s | %.0f / %.0f s | %.1f s | %.0f (%.0f) | %.0f | %.0f |"
        % (
            task, harness, model, middle(group, "seconds"), middle(other, "seconds"), dollars(costs[0]), dollars(costs[1]), middle(group, "gradle_seconds"),
            middle(other, "gradle_seconds"), inside("hook_seconds"), inside("analyses"), inside("analyses_cached"), inside("findings_told"), inside("stops_held"),
        )
    )

print("\nBy level, summed over one median session per task and model:\n")
print("| Level | Entangler | Runtime | Cost | In Gradle | `check` passes | Hidden test passes |")
print("|---|---|---|---|---|---|---|")
levels = collections.defaultdict(list)
for (level, task, harness, model, arm), group in cells.items():
    levels[(level, group[0]["level"], arm)].append(group)
for (_, name, arm), groups in sorted(levels.items()):
    known = [statistics.median(row["cost_usd"] for row in group) for group in groups if None not in [row["cost_usd"] for row in group]]
    every = [row for group in groups for row in group]
    print(
        "| %s | %s | %.0f s | $%.2f | %.0f s | %d of %d | %d of %d |"
        % (
            name, arm, sum(statistics.median(row["seconds"] for row in group) for group in groups), sum(known),
            sum(statistics.median(row["gradle_seconds"] for row in group) for group in groups), sum(row["check_passes"] for row in every), len(every),
            sum(row["accepted"] for row in every), len(every),
        )
    )

total = [row["cost_usd"] for row in rows if row["cost_usd"] is not None]
print("\n%d sessions, $%.2f in all where the cost is known." % (len(rows), sum(total)))
