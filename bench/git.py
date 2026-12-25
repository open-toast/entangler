"""Times the git commands the worker runs in a worktree, to show what the repository's own state costs each hook.

usage: git.py <worktree> [--rounds 7] [--pause-ms 500]

Each run follows a pause, as a hook follows an agent's last one. Nothing is written: git runs with --no-optional-locks, as the
worker runs it.
"""
import argparse
import statistics
import subprocess
import time

parser = argparse.ArgumentParser()
parser.add_argument("worktree")
parser.add_argument("--rounds", type=int, default=7)
parser.add_argument("--pause-ms", type=int, default=500)
args = parser.parse_args()


def git(*words, stdin=None):
    return subprocess.run(["git", "-C", args.worktree, "--no-optional-locks", *words], input=stdin, capture_output=True, check=False)


tracked = git("ls-files", "-z").stdout.split(b"\0")
batch = b"".join(b"HEAD:" + name + b"\n" for name in tracked[:200:10] if name)
upstream = git("symbolic-ref", "--quiet", "refs/remotes/origin/HEAD").stdout.decode().strip()
base = git("merge-base", "HEAD", upstream).stdout.decode().strip()
logic = ["build.gradle", "build.gradle.kts", "gradle.properties", "gradle/*.gradle", "gradle/*.gradle.kts", "buildSrc"]
settings = ["settings.gradle", "settings.gradle.kts", "*/settings.gradle", "*/settings.gradle.kts"]

commands = [
    ("version, which is what starting git costs", ["--version"], None),
    ("the commit, on first sight of a checkout", ["rev-parse", "--verify", "--quiet", "HEAD"], None),
    ("status, after a shell command and at a stop", ["status", "--porcelain=v2", "--branch", "--no-renames", "--untracked-files=normal", "-z"], None),
    ("what 20 files held at the commit, for the files a shell command changed", ["cat-file", "--batch"], batch),
    ("where HEAD has been, after a commit made in the checkout", ["reflog", "show", "-n", "40", "--format=%H %gs", "HEAD"], None),
    ("where the branch left the default branch, when a command asks Gradle for analyzer tasks", ["merge-base", "HEAD", upstream], None),
    ("what the branch changes, for the same", ["diff", "--name-only", "--no-renames", "--diff-filter=d", "-z", base, "HEAD"], None),
    ("the builds of the worktree, once a minute", ["ls-files", "--"] + settings, None),
    ("the root build's logic files, once a minute", ["ls-files", "--cached", "--others", "--exclude-standard", "-z", "--"] + logic, None),
]

print("| Command | Median ms | Fastest ms | Slowest ms |")
print("|---|---|---|---|")
for label, words, stdin in commands:
    samples = []
    for _ in range(args.rounds):
        time.sleep(args.pause_ms / 1000)
        start = time.perf_counter()
        git(*words, stdin=stdin)
        samples.append((time.perf_counter() - start) * 1000)
    print(f"| {label} | {statistics.median(samples):.0f} | {min(samples):.0f} | {max(samples):.0f} |")
