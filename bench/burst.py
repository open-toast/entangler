"""One event that checks several files of one module at once, while another session checks a file elsewhere.

usage: bench/burst.py <worktree> <probe file> <module file>... [--rounds 10] [--pause-ms 2000] [--skip 2]

Each round sends every module file at the same instant with a new trailing comment, and the probe file with them. Reports how
long the whole event took, how long the probe took, and per analyzer the time from request to result and the time inside the
analyzer. Findings are compared with those of each file checked alone.
"""
import argparse
import statistics
import threading
import time

import client

parser = argparse.ArgumentParser()
parser.add_argument("worktree")
parser.add_argument("probe")
parser.add_argument("files", nargs="+")
parser.add_argument("--rounds", type=int, default=10)
parser.add_argument("--pause-ms", type=int, default=2000)
parser.add_argument("--skip", type=int, default=2)
arguments = parser.parse_args()

paths = [arguments.worktree + "/" + name for name in arguments.files]
probe = arguments.worktree + "/" + arguments.probe
contents = {path: open(path).read() for path in paths + [probe]}
salt = "%d" % time.time_ns()


def found(reply):
    return {analysis["analyzer"]: (analysis["outcome"], tuple(analysis["found"])) for analysis in reply["analyses"]}


reference = {}
for path in paths + [probe]:
    client.check(path, contents[path] + "\n// alone a %s\n" % salt)
    reference[path] = found(client.check(path, contents[path] + "\n// alone b %s\n" % salt))

events = []
probes = []
total = {}
inside = {}
differences = []
for round_number in range(arguments.rounds):
    time.sleep(arguments.pause_ms / 1000)
    replies = {}

    def one(path):
        begin = time.perf_counter()
        reply = client.check(path, contents[path] + "\n// burst %s %d\n" % (salt, round_number))
        replies[path] = ((time.perf_counter() - begin) * 1000, reply)

    threads = [threading.Thread(target=one, args=(path,)) for path in paths + [probe]]
    begin = time.perf_counter()
    for thread in threads:
        thread.start()
    for thread in threads[:-1]:
        thread.join()
    event = (time.perf_counter() - begin) * 1000
    threads[-1].join()
    for path, (_, reply) in replies.items():
        if found(reply) != reference[path]:
            differences.append((round_number, path.rsplit("/", 1)[-1], found(reply), reference[path]))
    if round_number < arguments.skip:
        continue
    events.append(event)
    probes.append(replies[probe][0])
    for path in paths:
        for analysis in replies[path][1]["analyses"]:
            total.setdefault(analysis["analyzer"], []).append(analysis["totalMicros"] / 1000)
            inside.setdefault(analysis["analyzer"], []).append(analysis["runMicros"] / 1000)


def spread(values):
    return "%.0f / %.0f" % (statistics.median(values), client.percentile(values, 0.9))


print("event of %d files, ms p50 / p90: %s" % (len(paths), spread(events)))
print("probe elsewhere, ms p50 / p90: %s" % spread(probes))
for analyzer in client.ANALYZERS:
    if analyzer in total:
        print("%-10s request to result %s (max %.0f), inside %s" % (analyzer, spread(total[analyzer]), max(total[analyzer]), spread(inside[analyzer])))
print("differences from alone: %d" % len(differences))
for difference in differences[:4]:
    print("  ", difference)
