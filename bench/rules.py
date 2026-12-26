"""What each rule costs: profiles the worker while sessions check files, then splits every analyzer's time among its rules.

usage: bench/rules.py <worktree> [--files bench/todo-files.txt] [--sessions 10] [--seconds 30] [--warm-seconds 15] [--rows 20]

Session i checks file i of the list back to back, as in load.py, so more sessions cover more files. The profile samples stacks
every millisecond. A sample belongs to the rule whose class is the first rule frame below the analyzer's entry point, so a rule is
charged for everything it calls, including type resolution it is the first to ask for. Shares are exact for the files checked.
Milliseconds per check are the share of the analyzer's median time inside the analyzer, which is an estimate.
"""
import argparse
import os
import re
import subprocess

import client
import jfr_owners

HERE = os.path.dirname(os.path.abspath(__file__))
# Analyzer, the frame its run starts at, owner regexes in order, and a frame whose samples belong to another analyzer.
ANALYZERS = [
    ("lint", r"LintBridge\.analyze", [r"[a-z]Detector(\$|$)", r"AnnotationHandler", r"\.lint\.(checks|translation)\."], None),
    ("detekt-tr", r"DetektBridge\.typed", [r"\.rules\.", r"KaDiagnosticProvider"], None),
    ("detekt", r"DetektBridge\.analyze", [r"\.rules\."], r"DetektBridge\.typed"),
    ("spotless", r"SpotlessBridge\.format", [r"[a-z]Rule(Wrapper)?(\$|$)"], None),
]
LABELS = {jfr_owners.NONE: "(the analyzer itself)", "KaDiagnosticProviderKt": "(compiler diagnostics, for the compile check)", "AnnotationHandler": "(annotation checks)"}

parser = argparse.ArgumentParser()
parser.add_argument("worktree")
parser.add_argument("--files", default=client.FILES)
parser.add_argument("--sessions", type=int, default=10)
parser.add_argument("--seconds", type=float, default=30)
parser.add_argument("--warm-seconds", type=float, default=15)
parser.add_argument("--rows", type=int, default=20)
parser.add_argument("--name", default="rules")
arguments = parser.parse_args()

profile = os.path.join(HERE, "profile.sh")
subprocess.run([profile, "start", arguments.name], check=True, stdout=subprocess.DEVNULL)
load = subprocess.run(
    ["python3", os.path.join(HERE, "load.py"), arguments.worktree, "--files", arguments.files, "--sessions", str(arguments.sessions),
     "--seconds", str(arguments.seconds), "--warm-seconds", str(arguments.warm_seconds), "--alone-seconds", "1"],
    capture_output=True, text=True, check=True,
).stdout
subprocess.run([profile, "stop", arguments.name], check=True, stdout=subprocess.DEVNULL)
row = next(line for line in load.split("\n") if line.startswith("| %d |" % arguments.sessions))
cells = [cell.strip() for cell in row.strip("|").split("|")]
header = next(line for line in load.split("\n") if line.startswith("| Sessions"))
names = [cell.strip() for cell in header.strip("|").split("|")]
inside = {name: float(re.search(r"\(([\d.]+)\)", cells[names.index(name)]).group(1)) for name, _, _, _ in ANALYZERS if name in names}

samples = list(jfr_owners.stacks(subprocess.run([profile, "samples", arguments.name], capture_output=True, text=True, check=True).stdout.split("\n"), "analysis-.*"))
print("%d sessions, %.0f s, %s checks/s, wall p50 / p90 / p99 %s ms, %d samples on analysis threads\n" % (arguments.sessions, arguments.seconds, cells[1], cells[2], len(samples)))
for analyzer, root, owners, without in ANALYZERS:
    counts = jfr_owners.attribute(samples, root, owners, without)
    total = sum(counts.values())
    if total == 0 or analyzer not in inside:
        continue
    print("### %s: %.0f ms per check, %d samples\n" % (analyzer, inside[analyzer], total))
    print("| Rule | Share | ms per check |")
    print("|---|---|---|")
    for name, count in counts.most_common(arguments.rows):
        print("| %s | %.1f%% | %.2f |" % (LABELS.get(name, name), 100.0 * count / total, inside[analyzer] * count / total))
    rest = sum(count for _, count in counts.most_common()[arguments.rows:])
    if rest:
        print("| (%d more) | %.1f%% | %.2f |" % (len(counts) - arguments.rows, 100.0 * rest / total, inside[analyzer] * rest / total))
    print()
