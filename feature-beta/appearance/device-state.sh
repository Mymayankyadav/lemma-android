#!/usr/bin/env bash

live_package_activities() {
  # Activity-stack entries and pending stops/finishes carry these labels. Orientation history can still name a retired activity.
  awk -v component="$package/" '
    BEGIN {
      # Android 16 renders SparseArray<SleepToken> as a map of these token entries.
      uptime = "[0-9]+ [(](now|in [0-9]+ ms|[0-9]+ ms ago)[)]"
      token = "-?[0-9]+=[{]\"[^\"{}]*\", display -?[0-9]+, acquire at " uptime "[}]"
      complete_footer = "^  SleepTokens=[{](" token "(, " token ")*)?[}][[:space:]]*$"
    }
    /^[[:space:]]*$/ { next }
    complete { malformed = 1; next }
    /^ACTIVITY_DUMP_STATUS=/ {
      if ($0 != "ACTIVITY_DUMP_STATUS=0" || !footer) malformed = 1
      complete = 1
      next
    }
    /^[[:space:]]*(\*\*\* SERVICE .* DUMP TIMEOUT|Error([[:space:]:]|$)|Failed([[:space:]:]|$)|Permission Denial|[^[:space:]]*SecurityException|Can.t find service)/ {
      malformed = 1
      next
    }
    /^ACTIVITY MANAGER ACTIVITIES \(dumpsys activity activities\)[[:space:]]*$/ {
      if (header) malformed = 1
      header = 1
    }
    /^Display #[0-9]+ \(activities from top to bottom\):[[:space:]]*$/ {
      if (!header || footer) malformed = 1
      display = 1
    }
    /^  SleepTokens=/ {
      if (!display || !records || footer || $0 !~ complete_footer) malformed = 1
      footer = 1
    }
    /^[[:space:]]*(\*[[:space:]]+)?((Hist|Fin|Stop)[[:space:]]+#[0-9]+:|Resumed:)/ {
      if (!display || footer || $0 !~ /ActivityRecord[{]-?[0-9]+ u[0-9]+ [^[:space:]\/{}]+\/[^[:space:]{}]+ t-?[0-9]+[[:space:]}]/) {
        malformed = 1
        next
      }
      records++
      if (index($0, " " component)) live[++matched] = $0
    }
    END {
      if (!header || !display || !records || !footer || !complete || malformed) exit 1
      for (i = 1; i <= matched; i++) print live[i]
    }
  '
}

canary_process_state() {
  awk '
    /^[[:space:]]*$/ { next }
    /^PIDOF_STATUS=[01]$/ && !status { status = $0; next }
    !status && /^[[:space:]]*[1-9][0-9]*([[:space:]]+[1-9][0-9]*)*[[:space:]]*$/ { pids += NF; next }
    { malformed = 1 }
    END {
      if (malformed) exit 1
      if (status == "PIDOF_STATUS=1" && pids == 0) print "stopped"
      else if (status == "PIDOF_STATUS=0" && pids > 0) print "running"
      else exit 1
    }
  '
}
