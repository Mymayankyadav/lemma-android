#!/bin/sh
# Rebuild the audited Git objects in a new, disposable bare repository.
set -eu
if [ "$#" -ne 2 ]; then
    echo 'Usage: sh scripts/filter-a1-history.sh <full public lemma clone> <new bare directory>' >&2
    exit 2
fi
source_dir=$(git -C "$1" rev-parse --absolute-git-dir)
dest=$2
docs=$(cd "$(dirname "$0")/../docs/current/a1" && pwd)
source_commit=8df847d5040d87ec4f8d7ce4cb77a10b8f888c2e
expected=785171b8a7874d1dcb53a22627121b28c7009374

test "$(git --git-dir="$source_dir" rev-parse --is-shallow-repository)" = false
git --git-dir="$source_dir" merge-base --is-ancestor "$source_commit" HEAD
test ! -e "$dest" || { echo 'Destination must be new' >&2; exit 1; }
mkdir -- "$dest"
git -C "$dest" init -q --bare --initial-branch=main
git -C "$dest" fetch -q --no-tags "$source_dir" "$source_commit:refs/heads/main"
git -C "$dest" filter-repo --force --preserve-commit-hashes \
    --paths-from-file "$docs/paths.txt" \
    --filename-callback 'return None if filename == b"android/app/firebase.properties" else filename'
git -C "$dest" fsck --full
test "$(git -C "$dest" rev-parse HEAD)" = "$expected"
cmp "$dest/filter-repo/commit-map" "$docs/commit-map.txt"
echo "Verified filtered history $expected"
