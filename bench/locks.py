"""Time threads spent blocked, from a JFR recording of contended monitor enters and parks.

usage: jfr print --events jdk.JavaMonitorEnter,jdk.ThreadPark --stack-depth 48 file.jfr | python3 locks.py <thread regex> [rows]

A contended monitor enter is a thread waiting for a `synchronized` block that another thread is in. A park is a thread waiting inside
java.util.concurrent: for a lock, for a result, or for work. Each event is attributed to its innermost frame that is not the JDK's,
so the report says whose code was waiting. Parks with no such frame are threads waiting for work and are reported as idle.
"""
import collections
import re
import sys

thread_pattern = re.compile(sys.argv[1])
rows = int(sys.argv[2]) if len(sys.argv) > 2 else 25

JDK = ("java.", "jdk.", "sun.", "javax.")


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
kind = duration = waited_on = name = None
frames = []
for line in sys.stdin:
    if line.startswith("jdk.JavaMonitorEnter") or line.startswith("jdk.ThreadPark"):
        kind = "monitor" if line.startswith("jdk.JavaMonitorEnter") else "park"
        duration = waited_on = name = None
        frames = []
        continue
    if kind is None:
        continue
    match = re.match(r"\s+duration = (.*)", line)
    if match:
        duration = millis(match.group(1))
        continue
    match = re.match(r"\s+(?:monitorClass|parkedClass) = (\S+)", line)
    if match:
        waited_on = match.group(1)
        continue
    match = re.match(r'\s+eventThread = "([^"]*)"', line)
    if match:
        name = match.group(1)
        continue
    match = re.match(r"\s+([\w.$<>\-]+)\(.*\)", line)
    if match:
        frames.append(match.group(1))
        continue
    if line.startswith("}"):
        if duration is not None and name is not None and thread_pattern.fullmatch(name):
            site = next((frame for frame in frames if not frame.startswith(JDK)), None)
            if kind == "park" and site is None:
                idle.add(duration)
            else:
                by_site[(kind, waited_on or "?", site or "?")].add(duration)
                by_kind[kind].add(duration)
        kind = None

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
