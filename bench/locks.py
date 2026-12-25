"""Time threads spent blocked, from a JFR recording of contended monitor enters and parks.

usage: jfr print --events jdk.JavaMonitorEnter,jdk.ThreadPark --stack-depth 48 file.jfr | python3 locks.py <thread regex> [rows]

A contended monitor enter is a thread waiting for a `synchronized` block that another thread is in. A park is a thread waiting inside
java.util.concurrent: for a lock, for a result, or for work. Each event is attributed to its innermost frame that is not the JDK's,
so the report says whose code was waiting. Parks with no such frame are threads waiting for work and are reported as idle.
"""
import collections
import re
import sys

import jfr_samples

thread_pattern = re.compile(sys.argv[1])
rows = int(sys.argv[2]) if len(sys.argv) > 2 else 25

JDK = ("java.", "jdk.", "sun.", "javax.")
KINDS = {"jdk.JavaMonitorEnter": "monitor", "jdk.ThreadPark": "park"}


def millis(text):
    total = 0.0
    for value, unit in re.findall(r"([\d.,]+) (ms|s|m|h|d)\b", text):
        total += float(value.replace(",", "")) * {"ms": 1, "s": 1_000, "m": 60_000, "h": 3_600_000, "d": 86_400_000}[unit]
    return total


class Total:
    def __init__(self):
        self.count = 0
        self.millis = 0.0
        self.longest = 0.0

    def add(self, duration):
        self.count += 1
        self.millis += duration
        self.longest = max(self.longest, duration)


by_site = collections.defaultdict(Total)
by_kind = collections.defaultdict(Total)
idle = Total()
for event, fields, frames in jfr_samples.events(sys.stdin, KINDS):
    name = jfr_samples.thread(fields.get("eventThread"))
    if "duration" not in fields or name is None or not thread_pattern.fullmatch(name):
        continue
    kind = KINDS[event]
    duration = millis(fields["duration"])
    waited_on = (fields.get("monitorClass") or fields.get("parkedClass") or "?").split()[0]
    site = next((frame for frame in frames if not frame.startswith(JDK)), None)
    if kind == "park" and site is None:
        idle.add(duration)
    else:
        by_site[(kind, waited_on, site or "?")].add(duration)
        by_kind[kind].add(duration)

print("| Waiting in | Waits | Total ms | Longest ms |")
print("|---|---|---|---|")
for kind in ("monitor", "park"):
    total = by_kind[kind]
    print(f"| {kind}, all | {total.count} | {total.millis:.1f} | {total.longest:.2f} |")
print(f"| park with no frame outside the JDK (waiting for work) | {idle.count} | {idle.millis:.1f} | {idle.longest:.2f} |")
print()
print("| Kind | Waited on | Innermost frame outside the JDK | Waits | Total ms | Longest ms |")
print("|---|---|---|---|---|---|")
for (kind, waited_on, site), total in sorted(by_site.items(), key=lambda item: -item[1].millis)[:rows]:
    print(f"| {kind} | {waited_on} | {site} | {total.count} | {total.millis:.1f} | {total.longest:.2f} |")
