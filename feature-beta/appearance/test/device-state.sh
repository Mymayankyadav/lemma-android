#!/usr/bin/env bash
set -euo pipefail

source "$(dirname -- "$0")/../device-state.sh"
package=io.github.mymayankyadav.lemma.canary.preflight
header='ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)'
display='Display #0 (activities from top to bottom):'
launcher='  * Hist #0: ActivityRecord{5 u0 com.example/.Home t1}'
orientation="        source=ActivityRecord{133077300 u0 $package/io.github.mymayankyadav.lemma.canary.AppearanceActivity t11} SCREEN_ORIENTATION_UNSPECIFIED"
activity="  * Hist  #0: ActivityRecord{1 u0 $package/.AppearanceActivity t17}"
stopping="  Stop #1: ActivityRecord{2 u0 $package/.AppearanceActivity t-1}"
finishing="  * Fin #2: ActivityRecord{3 u0 $package/.AppearanceActivity t17 f}}"
resumed="  Resumed: ActivityRecord{4 u0 $package/.AppearanceActivity t17}"
footer='  SleepTokens={}'
terminal='ACTIVITY_DUMP_STATUS=0'
service_timeout="*** SERVICE 'activity' DUMP TIMEOUT (10000ms) EXPIRED ***"

activity_dump() {
  printf '%s\n' "$header" "$display" "$launcher" "$@"
}

reject_activity_dump() {
  if activity_dump "$@" | live_package_activities; then
    printf 'Accepted an incomplete activities dump: %s\n' "$*" >&2
    exit 1
  fi
}

[[ -z $(activity_dump "$orientation" "$footer" '  mDemoteTopAppReasons=1' "$terminal" | live_package_activities) ]]
expected=$(printf '%s\n' "$activity" "$stopping" "$finishing" "$resumed")
[[ $(activity_dump "$orientation" "$activity" "$stopping" "$finishing" "$resumed" "$footer" "$terminal" | live_package_activities) == "$expected" ]]
reject_activity_dump "$service_timeout" "$terminal"
reject_activity_dump "$footer" "$service_timeout" "$terminal"
reject_activity_dump "Error with service 'activity' while dumping: DEAD_OBJECT" "$footer" "$terminal"
reject_activity_dump "$footer"
reject_activity_dump "$terminal"
reject_activity_dump "$footer" 'ACTIVITY_DUMP_STATUS=1'
reject_activity_dump "$footer" "$terminal" "$terminal"
reject_activity_dump "$footer" "$terminal" "$service_timeout"
reject_activity_dump "$footer" "$activity" "$terminal"
reject_activity_dump '  * Hist #0: ActivityRecord{missing fields}' "$footer" "$terminal"
if printf '%s\n' "$display" "$launcher" "$footer" "$terminal" | live_package_activities; then exit 1; fi
if printf '%s\n' "$header" "$launcher" "$footer" "$terminal" | live_package_activities; then exit 1; fi

[[ $(printf '\nPIDOF_STATUS=1\n' | canary_process_state) == stopped ]]
[[ $(printf '41 700\nPIDOF_STATUS=0\n' | canary_process_state) == running ]]
for output in '' 'PIDOF_STATUS=0' 'PIDOF_STATUS=127' $'41\nPIDOF_STATUS=1' $'0\nPIDOF_STATUS=0' $'not-a-pid\nPIDOF_STATUS=0' $'PIDOF_STATUS=1\nPIDOF_STATUS=1'; do
  if printf '%s\n' "$output" | canary_process_state; then
    printf 'Accepted an invalid process listing: %s\n' "$output" >&2
    exit 1
  fi
done
printf 'Android activity and PID parser fixtures passed.\n'
