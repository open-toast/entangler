#!/bin/sh
# Records a JFR profile of the running worker and prints call trees per thread.
#   bench/profile.sh start <name>     1 ms Java and native samples, deep stacks
#   bench/profile.sh stop <name>      writes var/tmp/<name>.jfr
#   bench/profile.sh threads <name>   sample counts per thread
#   bench/profile.sh tree <name> <thread> [min percent] [root frame regex] [max depth]
#   bench/profile.sh view <name> <jfr view name>
home=$(cd "$(dirname "$0")/.." && pwd)
file="$home/var/tmp/$2.jfr"
jdk() {
    pid=$("$home/bin/entangler" status | sed -n 's/^pid \([0-9]*\).*/\1/p')
    dirname "$(ps -o comm= -p "$pid")"
}
samples() {
    "$(jdk)/jfr" print --events jdk.ExecutionSample,jdk.NativeMethodSample --stack-depth 2048 "$file"
}
case "${1:-}" in
    start)
        tools=$(jdk)
        "$tools/jcmd" "$pid" JFR.configure stackdepth=2048 >/dev/null
        "$tools/jcmd" "$pid" JFR.start "name=$2" settings=profile 'jdk.ExecutionSample#period=1ms' 'jdk.NativeMethodSample#period=1ms' "filename=$file" | tail -1
        ;;
    stop)
        tools=$(jdk)
        "$tools/jcmd" "$pid" JFR.stop "name=$2" | tail -1
        ;;
    threads)
        samples | python3 "$home/bench/jfr_tree.py" -
        ;;
    tree)
        samples | python3 "$home/bench/jfr_tree.py" "$3" "${4:-2}" "${5:-}" "${6:-60}"
        ;;
    view)
        "$(jdk)/jfr" view "$3" "$file"
        ;;
    *)
        sed -n '2,7p' "$0"
        ;;
esac
