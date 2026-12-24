"""Which code owns the time under one frame of a JFR profile.

A sample goes to the first frame below the root frame whose class matches the first owner regex. A sample with no such frame is
tried against the next owner regex, and one that matches none goes to "(none)".

usage: bench/profile.sh samples <name> | python3 jfr_owners.py <thread regex> <root frame regex> <owner regex>... [--without REGEX] [--rows N]
For example, lint's detectors by cost: jfr_owners.py 'analysis-.*' 'LintBridge.apply' '\\.lint\\.checks\\.' 'AnnotationHandler'
"""
import argparse
import collections
import re
import sys

NONE = "(none)"


def stacks(lines, thread):
    """Yields every sample on a thread whose whole name matches, as its frames from the outermost in."""
    current = None
    name = None
    for line in lines:
        if line.startswith("jdk.ExecutionSample") or line.startswith("jdk.NativeMethodSample"):
            current = []
            name = None
            continue
        if current is None:
            continue
        match = re.match(r'\s+sampledThread = "([^"]*)"', line)
        if match:
            name = match.group(1)
            continue
        match = re.match(r"\s+([\w.$<>\-]+)\(.*\)", line)
        if match:
            current.append(match.group(1))
            continue
        if line.startswith("}"):
            if name is not None and current and re.fullmatch(thread, name):
                yield list(reversed(current))
            current = None


def owner(frames, patterns):
    for pattern in patterns:
        for frame in frames:
            owner_class = frame.rsplit(".", 1)[0]
            if re.search(pattern, owner_class):
                return owner_class.split("$")[0].rsplit(".", 1)[-1]
    return NONE


def attribute(samples, root, patterns, without=None):
    """Counts the samples under the root frame by owner. Samples with a frame matching `without` below the root are left out."""
    owners = collections.Counter()
    for stack in samples:
        for index, frame in enumerate(stack):
            if re.search(root, frame):
                below = stack[index + 1:]
                if without is None or not any(re.search(without, other) for other in below):
                    owners[owner(below, patterns)] += 1
                break
    return owners


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("thread")
    parser.add_argument("root")
    parser.add_argument("owners", nargs="+")
    parser.add_argument("--without")
    parser.add_argument("--rows", type=int, default=30)
    arguments = parser.parse_args()
    counts = attribute(stacks(sys.stdin, arguments.thread), arguments.root, arguments.owners, arguments.without)
    total = sum(counts.values()) or 1
    print("samples under %s: %d" % (arguments.root, total))
    for name, count in counts.most_common(arguments.rows):
        print("%5.1f%%  %s" % (100.0 * count / total, name))
