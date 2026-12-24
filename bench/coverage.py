"""How each analyzer fares on a sample of files from every source set: OK, DEGRADED, SKIPPED or FAILED, with the reasons.

usage: coverage.py <worktree> [--per-set N] [--sets main,test,...] [--seed N] [--exclude prefix,...]
Samples tracked Kotlin files under src/<source set>/ and sends them through `bin/entangler check`."""
import argparse
import collections
import os
import random
import re
import subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
OUTCOMES = ("OK", "DEGRADED", "SKIPPED", "FAILED")
parser = argparse.ArgumentParser()
parser.add_argument("worktree")
parser.add_argument("--per-set", type=int, default=120)
parser.add_argument("--sets", default="main,test,testFixtures,androidTest")
parser.add_argument("--seed", type=int, default=7)
parser.add_argument("--exclude", default="")
parser.add_argument("--batch", type=int, default=30)
args = parser.parse_args()

tracked = subprocess.run(["git", "-C", args.worktree, "ls-files", "*.kt"], capture_output=True, text=True, check=True).stdout.split("\n")
excluded = tuple(prefix for prefix in args.exclude.split(",") if prefix)
by_set = collections.defaultdict(list)
for path in tracked:
    match = re.search(r"/src/([^/]+)/", path)
    if match and not path.startswith(excluded):
        by_set[match.group(1)].append(path)

outcomes = collections.Counter()
reasons = collections.Counter()
millis = collections.defaultdict(list)
analyzers = []
for source_set in args.sets.split(","):
    files = by_set.get(source_set, [])
    sample = random.Random(args.seed).sample(files, min(args.per_set, len(files)))
    for start in range(0, len(sample), args.batch):
        batch = sample[start:start + args.batch]
        output = subprocess.run([os.path.join(HERE, "..", "bin", "entangler"), "check"] + batch, cwd=args.worktree, capture_output=True, text=True).stdout
        for line in output.split("\n"):
            parts = line.split(None, 4)
            if not line.startswith("  ") or len(parts) < 4 or parts[1] not in OUTCOMES:
                continue
            analyzer, outcome = parts[0], parts[1]
            if analyzer not in analyzers:
                analyzers.append(analyzer)
            outcomes[(source_set, analyzer, outcome)] += 1
            if outcome == "OK":
                millis[(source_set, analyzer)].append(float(parts[2]))
            elif len(parts) > 4:
                reasons[(source_set, analyzer, outcome, re.sub(r"\d+", "N", parts[4])[:110])] += 1
    print(f"{source_set}: {len(sample)} of {len(files)} files", flush=True)

print()
print("| Source set | Analyzer | OK | DEGRADED | SKIPPED | FAILED |")
print("|---|---|---|---|---|---|")
for source_set in args.sets.split(","):
    for analyzer in analyzers:
        counts = [outcomes[(source_set, analyzer, outcome)] for outcome in OUTCOMES]
        if sum(counts):
            print(f"| {source_set} | {analyzer} | " + " | ".join(str(count) for count in counts) + " |")
print()
for (source_set, analyzer, outcome, reason), count in sorted(reasons.items(), key=lambda item: (item[0][0], item[0][1], -item[1])):
    print(f"{source_set} {analyzer} {outcome} x{count}: {reason}")
