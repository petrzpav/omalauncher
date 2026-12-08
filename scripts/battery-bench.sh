#!/usr/bin/env bash
set -euo pipefail

usage() {
  cat >&2 <<'EOF'
scripts/battery-bench.sh: what the launcher costs while the phone does one thing.

  battery-bench.sh [options] <label>

Measures for --seconds (default 60) and prints one tab-separated line:
  label, saver, seconds, cpu % of one core taken by the launcher's own process, and by its
  Linux processes (with the ones that ended in between, through their parents),
  thread wakeups a second (all of the launcher's threads), main-thread wakeups a second,
  frames the launcher drew a second.

  --package ID   default dev.omalauncher
  --seconds N    default 60
  --saver on|off turn battery saver on or off first (fakes unplugged; reset with --reset)
  --reset        give the battery back to Android and turn saver off, then exit
  --header       print the column names first

Leave the phone still on the screen to measure. Needs one device, or ANDROID_SERIAL.
EOF
  exit 2
}

pkg=dev.omalauncher
seconds=60
saver=
header=
while [ $# -gt 0 ]; do
  case $1 in
    --package) pkg=$2; shift 2 ;;
    --seconds) seconds=$2; shift 2 ;;
    --saver) saver=$2; shift 2 ;;
    --header) header=1; shift ;;
    --reset)
      adb shell settings put global low_power 0
      adb shell cmd battery reset
      exit 0
      ;;
    -h | --help) usage ;;
    -*) usage ;;
    *) break ;;
  esac
done
[ $# -eq 1 ] || usage
label=$1

case $saver in
  on)
    adb shell cmd battery unplug
    adb shell settings put global low_power 1
    ;;
  off) adb shell settings put global low_power 0 ;;
  '') ;;
  *) usage ;;
esac

uid=$(adb shell pm list packages -U "$pkg" | tr -d '\r' | awk -v p="package:$pkg" '$1 == p { sub("uid:", "", $2); print $2 }')
[ -n "$uid" ] || { echo "$pkg isn't installed" >&2; exit 1; }
main=$(adb shell pidof "$pkg" | awk '{print $1}')
[ -n "$main" ] || { echo "$pkg isn't running" >&2; exit 1; }

sample() {
  adb shell "
    cpu=0
    for s in /proc/[0-9]*/status; do
      d=\${s%/status}
      grep -q \"^Uid:[[:space:]]*$uid[[:space:]]\" \$s 2>/dev/null || continue
      set -- \$(cut -d')' -f2 \$d/stat 2>/dev/null)
      cpu=\$((cpu + \${12:-0} + \${13:-0} + \${14:-0} + \${15:-0}))
    done
    wakes=0
    for t in /proc/$main/task/*/status; do
      v=\$(grep -E '^(non)?voluntary_ctxt_switches' \$t 2>/dev/null | awk '{s+=\$2} END {print s+0}')
      wakes=\$((wakes + v))
    done
    mainw=\$(grep -E '^(non)?voluntary_ctxt_switches' /proc/$main/status | awk '{s+=\$2} END {print s+0}')
    set -- \$(cut -d')' -f2 /proc/$main/stat)
    app=\$((\${12} + \${13}))
    echo \$cpu \$app \$wakes \$mainw \$(getconf CLK_TCK 2>/dev/null || echo 100)
  "
}

frames() {
  adb shell dumpsys gfxinfo "$pkg" | awk -F': ' '/Total frames rendered/ {print $2; exit}'
}

adb shell dumpsys gfxinfo "$pkg" reset >/dev/null
read -r cpu0 app0 wakes0 main0 hz < <(sample)
f0=$(frames)
sleep "$seconds"
read -r cpu1 app1 wakes1 main1 _ < <(sample)
f1=$(frames)
on=$(adb shell settings get global low_power | tr -d '\r')

[ -n "$header" ] && printf 'label\tsaver\tseconds\tlauncher cpu%%\tlinux cpu%%\twakeups/s\tmain wakeups/s\tframes/s\n'
awk -v l="$label" -v s="$([ "$on" = 1 ] && echo on || echo off)" -v n="$seconds" -v hz="$hz" \
  -v c0="$cpu0" -v c1="$cpu1" -v a0="$app0" -v a1="$app1" -v w0="$wakes0" -v w1="$wakes1" -v m0="$main0" -v m1="$main1" -v f0="${f0:-0}" -v f1="${f1:-0}" \
  'BEGIN { printf "%s\t%s\t%d\t%.1f\t%.1f\t%.0f\t%.0f\t%.1f\n", l, s, n, (a1 - a0) * 100 / hz / n, ((c1 - c0) - (a1 - a0)) * 100 / hz / n, (w1 - w0) / n, (m1 - m0) / n, (f1 - f0) / n }'
