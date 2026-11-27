#!/usr/bin/env bash
# Sync the Listen Together C++ core from the main repo (adilabdu/tunegram) into TunegramCore/core.
#
# Usage: TunegramCore/sync-core.sh [path-to-tunegram-repo]   copy core/{CMakeLists.txt,include,src}
#        TunegramCore/sync-core.sh --check [path]             exit 1 if the copy differs from the repo
# Default repo path: $TUNEGRAM_REPO, else ../telegram-music next to the work dir.
#
# Why a synced copy and not a submodule: the core is ~3k lines in 12 files, while the main repo
# also carries the backend, docs and design assets. A copy keeps this fork buildable on its own
# (CI already clones 20 submodules), and core/CORE_VERSION records exactly which commit it is.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECK=0
if [ "${1:-}" = "--check" ]; then CHECK=1; shift; fi
REPO="${1:-${TUNEGRAM_REPO:-$HOME/Documents/projects/telegram-music}}"
SRC="$REPO/core"
DST="$HERE/core"
[ -f "$SRC/include/tunegram/lt_core.h" ] || { echo "error: no core at $SRC" >&2; exit 1; }

REV="$(git -C "$REPO" log -1 --format=%H -- core 2>/dev/null || echo unknown)"
DIRTY=""
if [ -n "$(git -C "$REPO" status --porcelain -- core 2>/dev/null)" ]; then DIRTY="-dirty"; fi

if [ "$CHECK" = 1 ]; then
  rc=0
  diff -r "$SRC/include" "$DST/include" > /dev/null || rc=1
  diff -r "$SRC/src" "$DST/src" > /dev/null || rc=1
  diff "$SRC/CMakeLists.txt" "$DST/CMakeLists.txt" > /dev/null || rc=1
  if [ $rc = 0 ]; then echo "core copy matches $SRC ($REV$DIRTY)"; else echo "core copy differs from $SRC"; fi
  exit $rc
fi

rm -rf "$DST"
mkdir -p "$DST"
cp "$SRC/CMakeLists.txt" "$DST/"
cp -R "$SRC/include" "$DST/include"
cp -R "$SRC/src" "$DST/src"
printf 'adilabdu/tunegram core @ %s%s\n' "$REV" "$DIRTY" > "$DST/CORE_VERSION"
echo "synced core from $SRC ($REV$DIRTY)"
