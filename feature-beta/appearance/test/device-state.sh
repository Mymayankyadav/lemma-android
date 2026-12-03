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
populated_footer='  SleepTokens={-19={"keyguard", display 0, acquire at 123 (50 ms ago)}, 90={"Display-off", display 2, acquire at 456 (now)}}'
terminal='ACTIVITY_DUMP_STATUS=0'
service_timeout="*** SERVICE 'activity' DUMP TIMEOUT (10000ms) EXPIRED ***"

expect_parse() {
  local label=$1 parser=$2 expected_status=$3 expected_output=$4 actual_status=0 actual_output
  shift 4
  actual_output=$(printf '%s\n' "$@" | "$parser") || actual_status=$?
  if [[ "$actual_status" != "$expected_status" || "$actual_output" != "$expected_output" ]]; then
    printf '%s: expected status=%s output=%q, got status=%s output=%q\n' \
      "$label" "$expected_status" "$expected_output" "$actual_status" "$actual_output" >&2
    exit 1
  fi
}

expect_activities() {
  local label=$1 expected_status=$2 expected_output=$3
  shift 3
  expect_parse "$label" live_package_activities "$expected_status" "$expected_output" "$header" "$display" "$launcher" "$@"
}

expect_activities 'orientation reference is not a live task' 0 '' "$orientation" "$footer" '  mDemoteTopAppReasons=1' "$terminal"
expected=$(printf '%s\n' "$activity" "$stopping" "$finishing" "$resumed")
expect_activities 'live, stopping, finishing and resumed rows' 0 "$expected" \
  "$orientation" "$activity" "$stopping" "$finishing" "$resumed" "$footer" "$terminal"
expect_activities 'populated Android sleep-token map' 0 '' "$populated_footer" "$terminal"
expect_activities 'cut-off footer with a zero exit' 1 '' '  SleepTokens={' "$terminal"
expect_activities 'service timeout with a zero exit' 1 '' "$activity" "$service_timeout" "$terminal"
expect_activities 'timeout after a footer' 1 '' "$footer" "$service_timeout" "$terminal"
expect_activities 'service error with a zero exit' 1 '' "Error with service 'activity' while dumping: DEAD_OBJECT" "$footer" "$terminal"
expect_activities 'cut-off populated footer' 1 '' '  SleepTokens={-19={"keyguard", display 0, acquire at 123 (50 ms ago)}' "$terminal"
expect_activities 'non-map footer with a zero exit' 1 '' '  SleepTokens=unavailable' "$terminal"
expect_activities 'malformed map entry' 1 '' '  SleepTokens={keyguard}' "$terminal"
expect_activities 'missing command status' 1 '' "$footer"
expect_activities 'missing footer' 1 '' "$terminal"
expect_activities 'nonzero command status' 1 '' "$footer" 'ACTIVITY_DUMP_STATUS=1'
expect_activities 'duplicate command status' 1 '' "$footer" "$terminal" "$terminal"
expect_activities 'error after the status' 1 '' "$footer" "$terminal" "$service_timeout"
expect_activities 'live task after the footer' 1 '' "$footer" "$activity" "$terminal"
expect_activities 'malformed activity row' 1 '' '  * Hist #0: ActivityRecord{missing fields}' "$footer" "$terminal"
expect_parse 'missing activity header' live_package_activities 1 '' "$display" "$launcher" "$footer" "$terminal"
expect_parse 'missing display boundary' live_package_activities 1 '' "$header" "$launcher" "$footer" "$terminal"

expect_parse 'no target PIDs' canary_process_state 0 stopped 'PIDOF_STATUS=1'
expect_parse 'explicit positive PIDs' canary_process_state 0 running '41 700' 'PIDOF_STATUS=0'
for output in '' 'PIDOF_STATUS=0' 'PIDOF_STATUS=127' $'41\nPIDOF_STATUS=1' $'0\nPIDOF_STATUS=0' $'not-a-pid\nPIDOF_STATUS=0' $'PIDOF_STATUS=1\nPIDOF_STATUS=1'; do
  expect_parse 'malformed PID response' canary_process_state 1 '' "$output"
done
printf 'Android activity and PID parser fixtures passed.\n'
