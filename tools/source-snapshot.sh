#!/bin/bash
#
# SPDX-FileCopyrightText: The LineageOS Project
# SPDX-License-Identifier: Apache-2.0
#
# Records the exact source of a ROM tree for the build that follows: every project's
# commit (repo manifest -r, which `repo init -m` can sync back), plus every project
# that has uncommitted changes or a commit on no remote branch, since nobody else can
# get those sources.
#
# Run it from the top of the tree after syncing and applying any patches, right before
# building. The build then puts the result in the ROM as
# /system_ext/etc/source/manifest.xml and its hash in ro.malachite.source.id.
#
#   bash device/xiaomi/malachite/tools/source-snapshot.sh [-o <file>]

set -eo pipefail

device=$(cd "$(dirname "$0")/.." && pwd)
out=$device/source/source-manifest.xml
[ "$1" = -o ] && out=${2:?file}

[ -d .repo ] || { echo "Run this from the top of the ROM tree (where .repo is)." >&2; exit 1; }
command -v repo >/dev/null || { echo "repo is not in PATH." >&2; exit 1; }

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

echo "Recording the commit of every project..."
repo manifest -r -o "$tmp/manifest.xml"

echo "Checking every project for uncommitted or unpushed changes..."
# repo warns on stdout above 24 jobs, and only lines naming a project and its state
# count, so a warning can't mark the tree untraceable.
jobs=$(nproc)
[ "$jobs" -le 24 ] || jobs=24
# shellcheck disable=SC2016
repo forall -e -j"$jobs" -c '
  git update-index -q --refresh >/dev/null || exit 1
  state=
  git diff-index --quiet HEAD -- || {
    [ "$?" = 1 ] || exit 1
    state=uncommitted
  }
  published=
  refs=$(git for-each-ref --contains HEAD --format="%(refname:strip=2)" refs/remotes) || exit 1
  for ref in $refs; do
    case "$ref" in m/* | */HEAD) continue ;; esac
    remote=${ref%%/*}
    url=$(git remote get-url "$remote" 2>/dev/null)
    case "$url" in
      "" | /* | .* | file://*) continue ;;
      *://* | *:*) ;;
      *) continue ;;
    esac
    published=true
    break
  done
  [ -n "$published" ] || state="${state:+$state,}unpushed"
  [ -z "$state" ] || echo "malachite-state $REPO_PATH $state"
' | sed -n "s/^malachite-state //p" | LC_ALL=C sort > "$tmp/state"

# Preserve the manifest, including compact XML. Never publish a partial scan.
mkdir -p "$(dirname "$out")"
python3 - "$tmp" "$out" <<'PY'
import os
from pathlib import Path
import sys
import tempfile
import xml.etree.ElementTree as ET

tmp, out = map(Path, sys.argv[1:])
xml = (tmp / "manifest.xml").read_bytes()
if ET.fromstring(xml).tag != "manifest":
    sys.exit("Unexpected repo manifest root")
state = (tmp / "state").read_text().splitlines()
note = "every project is at a published commit"
if state:
    # XML comments cannot contain a double hyphen. Keep the raw paths in the console.
    note = "untraceable" + "".join("\n       " + line for line in state)
    while "--" in note:
        note = note.replace("--", "- -")
before, end, after = xml.rpartition(b"</manifest>")
if not end:
    sys.exit("Missing manifest closing tag")
data = before + f"  <!-- malachite-source: {note} -->\n".encode() + end + after
ET.fromstring(data)
with tempfile.NamedTemporaryFile(dir=out.parent, delete=False) as f:
    try:
        f.write(data)
        f.close()
        os.chmod(f.name, 0o644)
        os.replace(f.name, out)
    finally:
        Path(f.name).unlink(missing_ok=True)
PY

echo
echo "Source ID: src-$(sha256sum "$out" | cut -c1-12)"
echo "Saved to $out; the build puts it in the ROM."
if [ -s "$tmp/state" ]; then
  echo
  echo "Not traceable: these projects have uncommitted or unpushed changes."
  echo "Commit and push them, then run this again:"
  sed 's/^/  /' "$tmp/state"
  exit 2
fi
