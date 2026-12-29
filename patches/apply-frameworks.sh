#!/bin/bash
D=device/xiaomi/malachite/patches
apply_series() {
  local T="$1"
  shift
  [ -e "$T/.git" ] || return 0
  for F in "$@"; do
    [ -f "$F" ] || continue
    S=$(sed -n 's/^Subject: \(\[PATCH[^]]*\] \)\{0,1\}//p' "$F" | head -1)
    git -C "$T" log --format=%s -500 | grep -qF -- "$S" && continue
    if ! git -C "$T" -c user.name=malachite -c user.email=malachite@localhost am -q "$PWD/$F" >/dev/null 2>&1; then
      git -C "$T" am --abort >/dev/null 2>&1
      echo "malachite-patch-failed: $F does not apply to $T"; exit 0
    fi
  done
}
# SettingsGoogle (EvoX) replaces the battery page of Settings with its own copy.
for T in frameworks/base frameworks/native frameworks/av packages/apps/Settings \
    vendor/unbundled_google/packages/SettingsGoogle; do
  apply_series "$T" "$D/$T"/*.patch
done
# Native shared SIM slot 2 / eUICC selection (calls IMtkRadioExModem/slot2 MIPC_SET_ESIM_STATE)
apply_series packages/services/Telephony \
  "$D/native-esim/0001-TeleService-native-esim.patch" \
  "$D/native-esim/0002-TeleService-let-an-accepted-shared-SIM-switch-finish.patch"
apply_series packages/apps/Settings \
  "$D/native-esim/0002-Settings-native-esim.patch"
exit 0
