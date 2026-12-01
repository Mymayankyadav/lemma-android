#!/bin/sh
set -eu

if [ "$#" -ne 2 ]; then
  printf 'Usage: %s <upstream-checkout> <commit-or-ref>\n' "$0" >&2
  exit 2
fi

repo=$1
ref=$2

if ! commit=$(git -C "$repo" rev-parse --verify --end-of-options "${ref}^{commit}"); then
  printf 'Cannot resolve the requested upstream commit.\n' >&2
  exit 1
fi

if [ "$(git -C "$repo" cat-file -t "${commit}:android" 2>/dev/null)" != tree ]; then
  printf 'The selected commit has no android/ tree.\n' >&2
  exit 1
fi

printf 'Upstream commit %s\n\nAndroid tree and candidate companion paths\n' "$commit"
git -C "$repo" ls-tree --name-only "$commit" -- android
paths=$(git -C "$repo" -c core.quotePath=false ls-tree -r --name-only "$commit" -- \
  scripts .github/workflows tests/unit/android)
top_level_paths=$(git -C "$repo" ls-tree --name-only "$commit")
printf '%s\n' "$paths" "$top_level_paths" | awk '
  /^scripts\/android-[^/]+\.mjs$/ ||
  /^capacitor\.config\.[^/]+$/ ||
  /^\.github\/workflows\/android\.yml$/ ||
  /^package\.json$/ ||
  /^tests\/unit\/android\//
'
