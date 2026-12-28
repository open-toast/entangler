#!/bin/sh
# Copyright (c) 2026 Toast, Inc.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# Records a JFR profile of the running worker and prints call trees.
#   bench/profile.sh start <name>     1 ms Java and native samples, deep stacks
#   bench/profile.sh stop <name>      writes tmp/<name>.jfr in the worker's cache, which the worker deletes after a day
#   bench/profile.sh samples <name>   every sample with its stack, the input of `bench jfr-tree` and `bench jfr-owners`
#   bench/profile.sh threads <name>   sample counts per thread
#   bench/profile.sh tree <name> <thread regex> [min percent] [root frame regex] [max depth] [cut class regex]
#   bench/profile.sh view <name> <jfr view name>
#   bench/profile.sh lock-start <name>   every contended monitor enter and every park, instead of samples
#   bench/profile.sh locks <name> <thread regex> [rows]   time blocked, by the code that was waiting
# threads, tree and locks run the bench program: ./gradlew :bench:installDist
home=$(cd "$(dirname "$0")/.." && pwd)
bench="$home/bench/build/install/bench/bin/bench"
file="$("$home/bin/entangle" where | sed -n 's/^cache //p')/tmp/$2.jfr"
pid=$("$home/bin/entangle" status | sed -n 's/^pid \([0-9]*\).*/\1/p')
tools=$(dirname "$(ps -o comm= -p "$pid")")
samples() {
    "$tools/jfr" print --events jdk.ExecutionSample,jdk.NativeMethodSample --stack-depth 2048 "$file"
}
case "${1:-}" in
    start)
        "$tools/jcmd" "$pid" JFR.configure stackdepth=2048 >/dev/null
        "$tools/jcmd" "$pid" JFR.start "name=$2" settings=profile 'jdk.ExecutionSample#period=1ms' 'jdk.NativeMethodSample#period=1ms' "filename=$file" | tail -1
        ;;
    lock-start)
        "$tools/jcmd" "$pid" JFR.configure stackdepth=64 >/dev/null
        "$tools/jcmd" "$pid" JFR.start "name=$2" 'jdk.JavaMonitorEnter#enabled=true' 'jdk.JavaMonitorEnter#threshold=0ns' 'jdk.JavaMonitorEnter#stackTrace=true' \
            'jdk.ThreadPark#enabled=true' 'jdk.ThreadPark#threshold=0ns' 'jdk.ThreadPark#stackTrace=true' "filename=$file" | tail -1
        ;;
    stop)
        "$tools/jcmd" "$pid" JFR.stop "name=$2" | tail -1
        ;;
    samples)
        samples
        ;;
    threads)
        samples | "$bench" jfr-tree -
        ;;
    tree)
        samples | "$bench" jfr-tree "$3" "${4:-2}" "${5:-}" "${6:-60}" "${7:-}"
        ;;
    locks)
        "$tools/jfr" print --events jdk.JavaMonitorEnter,jdk.ThreadPark --stack-depth 48 "$file" | "$bench" locks "$3" "${4:-25}"
        ;;
    view)
        "$tools/jfr" view "$3" "$file"
        ;;
    *)
        sed -n '2,11p' "$0"
        ;;
esac
