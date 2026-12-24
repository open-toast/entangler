"""Keeps one thread busy for part of every period, to test how much activity keeps the CPU from slowing down between checks.

usage: bench/pulse.py <busy microseconds> <period microseconds>
Runs until killed. With 0 busy microseconds it only wakes up once per period.
"""
import sys
import time

busy = int(sys.argv[1]) * 1000
period = int(sys.argv[2]) / 1_000_000
while True:
    begin = time.perf_counter_ns()
    while time.perf_counter_ns() - begin < busy:
        pass
    time.sleep(max(0.0, period - busy / 1_000_000_000))
