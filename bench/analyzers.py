"""What each analyzer costs on each kind of file: the time inside the analyzer for content it has not seen.

usage: bench/analyzers.py <file>... [--paused 6] [--pause-ms 2000] [--rounds 30]

Each file is checked with a new trailing comment each time: once as its first check, then with a pause before each check, as an
agent has, then back to back. The files are only read. A file's analyzers are the ones its build wires for it, so files of
several kinds and repositories can be given at once, and the table has a row for each analyzer of each kind of file in each
repository. Restart the worker first for the first check to be the one that builds an analyzer's session.
"""
import argparse
import os
import statistics
import sys
import time

import client


def repository(path):
    directory = os.path.dirname(path)
    while directory != "/" and not os.path.exists(os.path.join(directory, ".git")):
        directory = os.path.dirname(directory)
    return os.path.basename(directory)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("files", nargs="+")
    parser.add_argument("--paused", type=int, default=6)
    parser.add_argument("--pause-ms", type=int, default=2000)
    parser.add_argument("--rounds", type=int, default=30)
    arguments = parser.parse_args()
    client.start()
    first, paused, hurried, kinds = {}, {}, {}, {}
    unexpected = 0
    number = 0
    for path in (os.path.realpath(file) for file in arguments.files):
        original = open(path).read()
        kind = (repository(path), os.path.splitext(path)[1])
        kinds[kind] = kinds.get(kind, 0) + 1
        mark = "#" if path.endswith(".toml") else "//"
        for into, count, pause in ((first, 1, 0), (paused, arguments.paused, arguments.pause_ms / 1000), (hurried, arguments.rounds, 0)):
            for _ in range(count):
                time.sleep(pause)
                number += 1
                reply = client.check(path, "%s\n%s bench %d %d\n" % (original, mark, os.getpid(), number))
                for analysis in reply.get("analyses", []):
                    if analysis["outcome"] != "OK" or analysis["cached"]:
                        unexpected += 1
                        if unexpected <= 5:
                            print("unexpected:", path, analysis, file=sys.stderr)
                        continue
                    into.setdefault(kind + (analysis["analyzer"],), []).append(analysis["runMicros"] / 1000)
    print("| Repository, kind of file | Analyzer | First check p50 | After a %.0f s pause p50 | p90 | Back to back p50 | p90 |" % (arguments.pause_ms / 1000))
    print("|---|---|---|---|---|---|---|")
    for kind, files in kinds.items():
        for analyzer in client.ANALYZERS:
            key = kind + (analyzer,)
            if key in hurried:
                row = (kind[0], kind[1], files, analyzer, statistics.median(first.get(key, [0])), statistics.median(paused.get(key, [0])))
                rest = (client.percentile(paused.get(key, [0]), 0.9), statistics.median(hurried[key]), client.percentile(hurried[key], 0.9))
                print("| %s `%s`, %d files | %s | %.0f ms | %.1f ms | %.1f ms | %.1f ms | %.1f ms |" % (row + rest))
    if unexpected:
        print("\n%d analyses were not a fresh OK" % unexpected)


main()
