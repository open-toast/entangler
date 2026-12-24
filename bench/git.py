"""Times the git commands the worker runs in a worktree, to show what the repository's own state costs each hook.

usage: git.py <worktree> [--rounds N] [--file <path relative to the worktree>]

Nothing is written: status runs with --no-optional-locks, as the worker runs it.
"""
import argparse
import statistics
import subprocess
import time

parser = argparse.ArgumentParser()
parser.add_argument("worktree")
parser.add_argument("--rounds", type=int, default=7)
parser.add_argument("--file", default=None)
args = parser.parse_args()


def git(*words, stdin=None):
    return subprocess.run(["git", "-C", args.worktree, *words], input=stdin, capture_output=True, check=False)


tracked = git("ls-files", "-z").stdout.split(b"\0")
path = args.file or next(name.decode() for name in tracked if name.endswith(b".kt"))
batch = b"".join(b"HEAD:" + name + b"\n" for name in tracked[:200:10] if name)

commands = [
    ("version (process start only)", ["--version"], None),
    ("rev-parse HEAD", ["rev-parse", "HEAD"], None),
    ("ls-files (index only)", ["ls-files"], None),
    ("status, as the stop hook runs it", ["--no-optional-locks", "status", "--porcelain=v2", "--branch", "--untracked-files=normal", "-z"], None),
    ("diff-index --cached HEAD", ["--no-optional-locks", "diff-index", "--cached", "--quiet", "HEAD"], None),
    ("show HEAD:<file>, as an edit's baseline is read", ["show", f"HEAD:{path}"], None),
    ("cat-file --batch for 20 files", ["cat-file", "--batch"], batch),
    ("log -1", ["log", "-1", "--format=%H"], None),
]

print("| Command | Median ms | Fastest ms | Slowest ms |")
print("|---|---|---|---|")
for label, words, stdin in commands:
    samples = []
    for _ in range(args.rounds):
        start = time.perf_counter()
        git(*words, stdin=stdin)
        samples.append((time.perf_counter() - start) * 1000)
    print(f"| {label} | {statistics.median(samples):.0f} | {min(samples):.0f} | {max(samples):.0f} |")
