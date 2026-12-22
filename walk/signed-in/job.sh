#!/usr/bin/env bash
# The signed-in walk on one Linux machine with Docker and /dev/kvm (GitHub's runner). One order, and it stops at the first
# thing that is not so: stack, person, proxy, health check, the runner's barrier, the emulator, the emulator's own barrier,
# and only then the app.
#   bash walk/signed-in/job.sh --core <core checkout> --apk <folder of apk.sh> [--only id,id]
# Needs: ANDROID_HOME with platform-tools, emulator and system-images;android-35;default;x86_64; the Supabase CLI
# (SUPABASE_CLI); sudo without a password. Results: build/signed-in/shots. Everything it starts, it stops.
set -euo pipefail
core= apk= only=()
while (($#)); do
  case "$1" in
    --core) core=$(realpath -e -- "$2"); shift 2 ;;
    --apk) apk=$(realpath -e -- "$2"); shift 2 ;;
    --only) [[ -z $2 ]] || only=(--only "$2"); shift 2 ;;
    *) echo 'usage: job.sh --core <core checkout> --apk <folder> [--only id,id]' >&2; exit 2 ;;
  esac
done
[[ -n $core && -n $apk ]] || { echo 'usage: job.sh --core <core checkout> --apk <folder> [--only id,id]' >&2; exit 2; }
cd "$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"
here=walk/signed-in work=$PWD/build/signed-in serial=emulator-5554 image='system-images;android-35;default;x86_64'
export ANDROID_HOME=${ANDROID_HOME:?} ANDROID_SERIAL=$serial
adb=$ANDROID_HOME/platform-tools/adb
walker=/var/tmp/lemma-walk
mkdir -p "$work/logs" "$work/shots"
stop() { echo "::error::signed-in walk: $1" >&2; exit 1; }
lap() { echo "== $1 (${SECONDS} s)"; }
# A program as the account that reaches only this machine.
as_walker() {
  sudo -n setpriv --reuid "$(id -u lemma-walk)" --regid "$(id -g lemma-walk)" --clear-groups env -i PATH="$PATH" HOME="$walker" \
    ANDROID_HOME="$ANDROID_HOME" ANDROID_USER_HOME="$walker/android" ANDROID_AVD_HOME="$walker/avd" JAVA_HOME="${JAVA_HOME:-}" "$@"
}
started=()
clean() {
  local status=$?
  trap - EXIT
  set +e
  "$adb" -s "$serial" emu kill > /dev/null 2>&1
  if id lemma-walk > /dev/null 2>&1; then sudo -n pkill -u lemma-walk; fi
  docker ps --format '{{.Names}}' | grep -E '^supabase_(edge_runtime|auth|kong|db)_lemma-walk$' | while read -r name; do
    docker logs --tail 400 "$name" > "$work/logs/$name.txt" 2>&1
  done
  for pid in "${started[@]}"; do kill "$pid" 2> /dev/null; done
  node $here/runner.mjs open
  node $here/stack.mjs down --work "$work" > /dev/null
  rm -rf "$work/core" "$work/state.json" "$work/callback.json"
  exit "$status"
}
trap clean EXIT

# An ordinary program may answer on 443, so the proxy needs no root.
sudo -n sysctl -q net.ipv4.ip_unprivileged_port_start=443
node $here/stack.mjs up --core "$core" --work "$work" --port 443
node $here/seed.mjs --core "$core" --work "$work"
node $here/proxy.mjs --state "$work/state.json" > "$work/logs/proxy.txt" 2>&1 & started+=($!)
WALK_PORT=8765 node walk/fixtures/serve.mjs > "$work/logs/fixtures.txt" 2>&1 & started+=($!)
for file in proxy fixtures; do
  timeout 20 bash -c "until grep -q '\"ready\":true' '$work/logs/$file.txt'; do sleep 0.3; done" || { cat "$work/logs/$file.txt"; stop "the $file server did not start"; }
done
lap 'the made-up person is in the stack'
node $here/check.mjs --core "$core" --work "$work"

node $here/runner.mjs close --work "$work"
node $here/runner.mjs prove --work "$work"
lap 'the runner account for the emulator reaches nothing outside'
sudo -n chmod 666 /dev/kvm
sudo -n rm -rf "$walker"
sudo -n install -d -o lemma-walk -g "$(id -g lemma-walk)" -m 755 "$walker" "$walker/android" "$walker/avd"
# The emulator's console (the test fingerprint) wants one shared word from its owner and from the walk; made here, for this run.
word=$(node -p 'crypto.randomUUID().replaceAll("-", "").slice(0, 16)')
umask 077
printf '%s' "$word" > "$HOME/.emulator_console_auth_token"
umask 022
printf '%s' "$word" | as_walker sh -c 'umask 077; cat > "$HOME/.emulator_console_auth_token"'
"$adb" kill-server > /dev/null 2>&1 || true
as_walker "$adb" start-server
printf 'no\n' | as_walker "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd --name lemma-walk --package "$image" --device pixel_7 --path "$walker/avd/lemma-walk.avd"
printf 'hw.ramSize=3072\ndisk.dataPartition.size=6G\nhw.keyboard=yes\n' | as_walker sh -c 'cat >> "$HOME/avd/lemma-walk.avd/config.ini"'
# The display, GPU and image are the phone walk's. Names are looked up nowhere: the emulator's own DNS points at this machine.
as_walker "$ANDROID_HOME/emulator/emulator" -avd lemma-walk -port 5554 -feature -Vulkan -dns-server 127.0.0.1 -no-metrics \
  -no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect > "$work/logs/emulator.txt" 2>&1 & started+=($!)
emulator=$!
limit=$((SECONDS + 420))
until [[ $(timeout 5 "$adb" -s "$serial" shell getprop sys.boot_completed 2> /dev/null | tr -d '\r') == 1 ]]; do
  kill -0 "$emulator" 2> /dev/null && ((SECONDS < limit)) || { tail -n 60 "$work/logs/emulator.txt"; stop 'the emulator did not start'; }
  sleep 2
done
"$adb" -s "$serial" shell wm dismiss-keyguard
lap 'the emulator is up, without the app'

node $here/emulator.mjs --serial "$serial" --work "$work" --apk "$apk"
lap 'the emulator is closed and proved'
status=0
node $here/walk.mjs --serial "$serial" --work "$work" --out "$work/shots" "${only[@]}" || status=$?
cp "$apk/sources.json" "$work/shots/"
[[ -z ${GITHUB_STEP_SUMMARY:-} || ! -f $work/shots/summary.md ]] || cat "$work/shots/summary.md" >> "$GITHUB_STEP_SUMMARY"
lap 'walked'
exit "$status"
