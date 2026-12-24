"""Checks that analyses give the same findings when many run at once as when each runs alone.

usage: bench/consistency.py <worktree> [--files bench/modules.txt] [--threads 10] [--seconds 60]
Each file is first checked alone, twice, to get its reference findings. Then the threads check random files at the same time and
every result is compared with the reference. Content differs from the file only in a trailing comment, so the cache never answers.
Files are read from the worktree and never written. Exits 1 on any difference.

Register the repository with a profile that has no baselines (profiles/project-unbaselined.json) to compare runs that have
findings, and with a low ENTANGLER_SESSIONS to make sessions open and close while others are in use.
"""
import argparse
import os
import random
import sys
import threading
import time

import client

parser = argparse.ArgumentParser()
parser.add_argument("worktree")
parser.add_argument("--files", default=os.path.join(os.path.dirname(os.path.abspath(__file__)), "modules.txt"))
parser.add_argument("--threads", type=int, default=10)
parser.add_argument("--seconds", type=float, default=60)
arguments = parser.parse_args()

paths = [os.path.join(arguments.worktree, line.strip()) for line in open(arguments.files) if line.strip() and not line.startswith("#")]
contents = {path: open(path).read() for path in paths}
client.start()
counter = [0]
counter_lock = threading.Lock()
notes = {}


def results(path):
    """Outcome and findings per analyzer for the file with a new trailing comment of fixed width."""
    with counter_lock:
        counter[0] += 1
        nonce = "%08x%08x" % (os.getpid(), counter[0])
    reply = client.check(path, contents[path] + "\n// consistency %s\n" % nonce, compiled=True)
    for analysis in reply.get("analyses", []):
        if analysis["outcome"] != "OK":
            notes[(path, analysis["analyzer"])] = "%s %s" % (analysis["outcome"], analysis.get("note"))
    return {analysis["analyzer"]: (analysis["outcome"], tuple(analysis["found"])) for analysis in reply.get("analyses", [])}


reference = {}
unstable = []
for path in paths:
    first = results(path)
    second = results(path)
    if first == second:
        reference[path] = first
    else:
        unstable.append(path)
stable = sorted(reference)
with_findings = sum(1 for path in stable if any(found for _, found in reference[path].values()))
total_findings = sum(len(found) for path in stable for _, found in reference[path].values())
not_ok = sum(1 for path in stable for outcome, _ in reference[path].values() if outcome != "OK")
print("reference: %d files, %d with findings, %d findings, %d analyses not OK, %d files differ between two runs alone" % (len(stable), with_findings, total_findings, not_ok, len(unstable)))
for (path, analyzer), note in sorted(notes.items()):
    print("  not OK: %s %s: %s" % (os.path.relpath(path, arguments.worktree), analyzer, note[:200]))

lock = threading.Lock()
checks = [0]
analyses = [0]
differences = []
deadline = time.time() + arguments.seconds


def session(seed):
    chooser = random.Random(seed)
    while time.time() < deadline:
        path = chooser.choice(stable)
        got = results(path)
        with lock:
            checks[0] += 1
            analyses[0] += len(got)
            for analyzer, expected in reference[path].items():
                if got.get(analyzer) != expected:
                    differences.append((path, analyzer, expected, got.get(analyzer)))


threads = [threading.Thread(target=session, args=(seed,)) for seed in range(arguments.threads)]
for thread in threads:
    thread.start()
for thread in threads:
    thread.join()
print("concurrent: %d threads, %d checks, %d analyses, %d differences" % (arguments.threads, checks[0], analyses[0], len(differences)))
for path, analyzer, expected, got in differences[:10]:
    print("  %s %s\n    alone:      %s\n    concurrent: %s" % (os.path.relpath(path, arguments.worktree), analyzer, str(expected)[:300], str(got)[:300]))
sys.exit(1 if differences or unstable else 0)
