#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 || ( $2 != --online && $2 != --offline ) ]]; then
  echo 'Usage: bash app/browser/session/prepare-kit.sh <cache-directory> --online|--offline' >&2
  exit 2
fi

browser=$(cd -- "$(dirname -- "$0")" && pwd)
revision=$(< "$browser/../kit.sha")
patches=("$browser/kit-host.patch" "$browser/kit-shell.patch" "$browser/kit-seat.patch" "$browser/kit-pages.patch" "$browser/kit-guard.patch"
  "$browser/kit-site-access.patch" "$browser/kit-site-access-visibility.patch" "$browser/kit-site-access-navigation.patch"
  "$browser/kit-owner-open.patch" "$browser/kit-search.patch" "$browser/kit-shared-personal-tabs.patch" "$browser/kit-companion-host.patch"
  "$browser/kit-private-gpu.patch" "$browser/kit-custom-controls.patch" "$browser/kit-go-open.patch"
  "$browser/kit-task-sheets.patch" "$browser/kit-drive-entry.patch"
  "$browser/kit-private-default.patch" "$browser/kit-one-window.patch")
if [[ ! $revision =~ ^[0-9a-f]{40}$ ]]; then
  echo 'Invalid browser Kit revision in app/browser/kit.sha' >&2
  exit 1
fi

mkdir -p -- "$1"
cache=$(cd -- "$1" && pwd)
patch_hash=$(cat "${patches[@]}" | git hash-object --stdin)
checkout="$cache/$revision-$patch_hash"
scratch=$(mktemp -d "$cache/.prepare-XXXXXX")
trap 'rm -rf -- "$scratch"' EXIT

if [[ ! -d $checkout ]]; then
  if [[ -n ${LEMMA_BROWSER_KIT_REPOSITORY:-} ]]; then
    repository=$(cd -- "$LEMMA_BROWSER_KIT_REPOSITORY" && pwd)
  elif [[ $2 == --offline ]]; then
    echo 'Browser Kit is missing from the cache. Prepare it online or set LEMMA_BROWSER_KIT_REPOSITORY to a local Git repository.' >&2
    exit 1
  else
    repository=https://github.com/Mymayankyadav/lemma-browser.git
  fi

  staged="$scratch/checkout"
  git init --quiet --template='' --object-format=sha1 "$staged"
  git -C "$staged" config core.autocrlf false
  git -C "$staged" fetch --no-tags --depth=1 "$repository" "$revision"
  test "$(git -C "$staged" rev-parse FETCH_HEAD)" = "$revision"
  git -C "$staged" checkout --detach --quiet "$revision"
  git -C "$staged" apply --index "${patches[@]}"

  # Concurrent builds can use the same cache once one complete checkout is in place.
  if ! mv -T -- "$staged" "$checkout" 2> "$scratch/move-error" && [[ ! -d $checkout ]]; then
    cat "$scratch/move-error" >&2
    exit 1
  fi
fi

# Reapply the approved patch to a separate index to verify all cached source files.
GIT_INDEX_FILE="$scratch/index" git -C "$checkout" read-tree "$revision"
GIT_INDEX_FILE="$scratch/index" git -C "$checkout" apply --cached "${patches[@]}"
expected_tree=$(GIT_INDEX_FILE="$scratch/index" git -C "$checkout" write-tree)
untracked=$(git -C "$checkout" ls-files --others --directory \
  --exclude='/browser-core/build/' --exclude='/browser-shell/build/' --exclude='/rules/build/')
if [[ $(git -C "$checkout" rev-parse HEAD) != "$revision" || -n $untracked ]] ||
    ! git -C "$checkout" diff-index --quiet --cached "$expected_tree" -- ||
    ! GIT_OPTIONAL_LOCKS=0 git -C "$checkout" diff --quiet --no-ext-diff; then
  echo "Browser Kit cache does not match the pinned source and patch: $checkout" >&2
  exit 1
fi

printf '%s\n' "$checkout"
