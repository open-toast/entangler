"""Checks the worker's baseline slices against the full largeapp baselines they were cut from, byte for byte.

usage: slices.py <worktree> <entangler>/var/tmp/baseline <list of the files that were checked>
Run it after checking the listed files, for example with consistency.py."""
import collections, glob, os, re, sys

worktree, slices_dir, files_list = sys.argv[1:4]
files = [line.strip() for line in open(files_list) if line.strip()]

def read(path):
    return open(path, "rb").read().decode("latin-1")

ID = re.compile(r"<ID>.*?</ID>", re.S)
ISSUE = re.compile(r"<issue .*?</issue>", re.S)
FILE = re.compile(r' file="([^"]*)"')

expected = {}
for name in ("config/detekt/baseline.xml", "config/detekt/detekt-typed-baseline.xml"):
    by_file = collections.defaultdict(list)
    for entry in ID.findall(read(os.path.join(worktree, name))):
        parts = entry.split(":", 2)
        if len(parts) == 3:
            by_file[parts[1]].append(entry)
    expected[name] = by_file
    print(f"{name}: {sum(map(len, by_file.values()))} entries naming {len(by_file)} file names")
lint = collections.defaultdict(list)
for issue in ISSUE.findall(read(os.path.join(worktree, "config/lint/baseline.xml"))):
    for path in set(FILE.findall(issue)):
        lint[path].append(issue)
expected["config/lint/baseline.xml"] = lint
print(f"config/lint/baseline.xml: {sum(map(len, lint.values()))} issue locations in {len(lint)} files")

wanted = collections.Counter()
for file in files:
    for name in ("config/detekt/baseline.xml", "config/detekt/detekt-typed-baseline.xml"):
        if os.path.basename(file) in expected[name]:
            wanted[(name, os.path.basename(file))] += 1
    if file in lint:
        wanted[("config/lint/baseline.xml", file)] += 1
print(f"of {len(files)} checked files: {len(wanted)} baseline slices should have entries")

found = set()
empty = wrong = 0
for path in glob.glob(os.path.join(slices_dir, "*.xml")):
    text = read(path)
    if "<SmellBaseline>" in text:
        entries = ID.findall(text)
        keys = {entry.split(":", 2)[1] for entry in entries}
        candidates = [(name, key) for key in keys for name in list(expected)[:2] if expected[name].get(key) == entries]
    else:
        entries = ISSUE.findall(text)
        keys = set.intersection(*[set(FILE.findall(issue)) for issue in entries]) if entries else set()
        candidates = [("config/lint/baseline.xml", key) for key in keys if lint.get(key) == entries]
    if not entries:
        empty += 1
    elif candidates:
        found.update(candidates)
    else:
        wrong += 1
        print("MISMATCH", path, len(entries), sorted(keys)[:3])
missing = [key for key in wanted if key not in found]
print(f"{len(glob.glob(os.path.join(slices_dir, '*.xml')))} slices on disk: {empty} without entries, {len(found)} equal to the full baseline's entries, {wrong} wrong; {len(missing)} expected slices missing")
for key in missing[:5]:
    print("  missing", key)
