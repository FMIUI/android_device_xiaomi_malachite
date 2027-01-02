#!/bin/bash
D=device/xiaomi/malachite/patches
# BoardConfig.mk consumes this marker from $(shell ...).
fail_patch() {
  echo "malachite-patch-failed: $*"
  exit 1
}
apply_series() {
  local T="$1" F S op line metadata gitdir history loaded=no
  shift
  [ -e "$T/.git" ] || return 0
  for F in "$@"; do
    [ -f "$F" ] || continue
    if [ "$loaded" = no ]; then
      gitdir=$(git -C "$T" rev-parse --absolute-git-dir) || fail_patch "cannot inspect $T"
      history=$(git -C "$T" log --format=%s -500) || fail_patch "cannot read $T history"
      loaded=yes
    fi
    # Use git's own decoding for folded or encoded mail headers.
    metadata=$(git -C "$T" mailinfo /dev/null /dev/null < "$F") || fail_patch "invalid mail $F"
    S=
    while IFS= read -r line; do
      if [[ "$line" == "Subject: "* ]]; then S=${line#Subject: }; break; fi
    done <<< "$metadata"
    [ -n "$S" ] || fail_patch "missing subject in $F"
    # Match the whole subject. Avoid false matches on longer subjects.
    if [[ $'\n'"$history"$'\n' == *$'\n'"$S"$'\n'* ]]; then
      continue
    fi
    for op in rebase-apply rebase-merge MERGE_HEAD CHERRY_PICK_HEAD REVERT_HEAD sequencer; do
      [ ! -e "$gitdir/$op" ] || fail_patch "pending Git operation in $T ($op)"
    done
    # Skip if the exact patch content is already present (e.g. merged upstream under a different subject).
    if git -C "$T" apply -R --check "$PWD/$F" >/dev/null 2>&1; then
      echo "malachite-patch-already-present: $F"
      continue
    fi
    if ! git -C "$T" -c user.name=malachite -c user.email=malachite@localhost am -q "$PWD/$F" >/dev/null 2>&1; then
      if [ -f "$gitdir/rebase-apply/applying" ]; then
        git -C "$T" am --abort >/dev/null 2>&1 || fail_patch "inspect failed am in $T"
      fi
      fail_patch "$F does not apply to $T"
    fi
    history+=$'\n'"$S"
  done
}
for T in frameworks/base frameworks/native frameworks/av packages/apps/Settings; do
  apply_series "$T" "$D/$T"/*.patch
done
# Native shared SIM slot 2 / eUICC selection (calls IMtkRadioExModem/slot2 MIPC_SET_ESIM_STATE)
apply_series packages/services/Telephony \
  "$D/native-esim/0001-TeleService-native-esim.patch" \
  "$D/native-esim/0002-TeleService-let-an-accepted-shared-SIM-switch-finish.patch"
apply_series packages/apps/Settings \
  "$D/native-esim/0002-Settings-native-esim.patch"
exit 0
