"""Call tree of JFR samples, Java and native, for the threads whose whole name matches a regex.

usage: jfr print --events jdk.ExecutionSample,jdk.NativeMethodSample --stack-depth 2048 file.jfr | python3 jfr_tree.py <thread regex> [min percent] [root frame regex] [max depth] [cut class regex]
With "-" as the thread regex, lists sample counts per thread instead. Analyzers share the analysis-N threads, so pick one analyzer
with the root frame regex, for example: jfr_tree.py 'analysis-.*' 2 'LintBridge.apply'
A stack is cut at the first frame below the root whose class matches the cut regex, and everything from there on counts as
"(cut)". With "!" before the regex, such stacks are left out instead, which leaves the tree of the analyzer's own time when the
regex names the rule classes.
"""
import collections
import re
import sys

thread = sys.argv[1]
threshold = float(sys.argv[2]) if len(sys.argv) > 2 and sys.argv[2] else 2.0
root_pattern = sys.argv[3] if len(sys.argv) > 3 and sys.argv[3] else None
max_depth = int(sys.argv[4]) if len(sys.argv) > 4 and sys.argv[4] else 60
cut_pattern = sys.argv[5] if len(sys.argv) > 5 and sys.argv[5] else None

by_thread = collections.Counter()
native = collections.Counter()
samples = []
selected_native = 0
current = None
name = None
kind = None
for line in sys.stdin:
    if line.startswith("jdk.ExecutionSample") or line.startswith("jdk.NativeMethodSample"):
        current = []
        name = None
        kind = line.split(" ")[0]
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
        if name is not None and current:
            by_thread[name] += 1
            if kind == "jdk.NativeMethodSample":
                native[name] += 1
            if thread != "-" and re.fullmatch(thread, name):
                selected_native += kind == "jdk.NativeMethodSample"
                samples.append(list(reversed(current)))
        current = None

if thread == "-":
    for name, count in by_thread.most_common(30):
        print("%7d  %-34s %d in native code" % (count, name, native[name]))
    sys.exit(0)

if root_pattern:
    trimmed = []
    for stack in samples:
        for index, frame in enumerate(stack):
            if re.search(root_pattern, frame):
                trimmed.append(stack[index:])
                break
    print("samples on %s: %d (%d in native code), under %s: %d" % (thread, len(samples), selected_native, root_pattern, len(trimmed)))
    samples = trimmed
else:
    print("samples on %s: %d (%d in native code)" % (thread, len(samples), selected_native))
if cut_pattern:
    drop = cut_pattern.startswith("!")
    pattern = cut_pattern.lstrip("!")
    kept = []
    for stack in samples:
        index = next((index for index, frame in enumerate(stack[1:], 1) if re.search(pattern, frame.rsplit(".", 1)[0])), None)
        if index is None:
            kept.append(stack)
        elif not drop:
            kept.append(stack[:index] + ["(cut)"])
    if drop:
        print("left out %d of %d samples with a frame matching %s" % (len(samples) - len(kept), len(samples), pattern))
    samples = kept
total = len(samples) or 1


class Node:
    __slots__ = ("count", "children")

    def __init__(self):
        self.count = 0
        self.children = collections.OrderedDict()


root = Node()
for stack in samples:
    node = root
    for frame in stack:
        child = node.children.get(frame)
        if child is None:
            child = Node()
            node.children[frame] = child
        child.count += 1
        node = child


def short(frame):
    parts = frame.split(".")
    return ".".join(parts[-2:]) if len(parts) > 2 else frame


def show(node, depth):
    if depth > max_depth:
        return
    for frame, child in sorted(node.children.items(), key=lambda item: -item[1].count):
        percent = 100.0 * child.count / total
        if percent < threshold:
            continue
        chain = [frame]
        tip = child
        while len(tip.children) == 1:
            only_frame, only = next(iter(tip.children.items()))
            if only.count < tip.count * 0.97:
                break
            chain.append(only_frame)
            tip = only
        label = short(chain[0]) if len(chain) == 1 else "%s ... %s (%d frames)" % (short(chain[0]), short(chain[-1]), len(chain))
        print("%s%5.1f%%  %s" % ("  " * depth, percent, label))
        show(tip, depth + 1)


show(root, 0)
leaves = collections.Counter(stack[-1] for stack in samples)
print("--- top self frames")
for frame, count in leaves.most_common(25):
    print("%5.1f%%  %s" % (100.0 * count / total, frame))
