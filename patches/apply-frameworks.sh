#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Apply patches/frameworks/base and patches/frameworks/native (GED KPI, FPSGO,
# SurfaceFlinger fixes) and (TypeFx, device name, doze refresh rate, haptics, flashlight)
# to frameworks/base, and patches/packages/apps/Settings (low light unlock switch) to Settings,
# on every build. A patch whose subject is already in the history is
# skipped; one that does not apply stops the build (BoardConfig.mk) so it gets refreshed.
D=device/xiaomi/malachite/patches
for T in frameworks/base frameworks/native frameworks/av packages/apps/Settings; do
  [ -e "$T/.git" ] || continue
  for F in "$D/$T"/*.patch; do
    [ -f "$F" ] || continue
    # Dolby Vision has its own script (apply-dolby-vision.sh), which may skip it.
    case "$F" in *Dolby-Vision*) continue;; esac
    S=$(sed -n 's/^Subject: \(\[PATCH[^]]*\] \)\{0,1\}//p' "$F" | head -1)
    git -C "$T" log --format=%s -500 | grep -qF -- "$S" && continue
    if ! git -C "$T" -c user.name=malachite -c user.email=malachite@localhost am -q "$PWD/$F" >/dev/null 2>&1; then
      git -C "$T" am --abort >/dev/null 2>&1
      echo "malachite-patch-failed: $F does not apply to $T"; exit 0
    fi
  done
done
# Native shared SIM slot 2 / eUICC selection (calls IMtkRadioExModem/slot2 MIPC_SET_ESIM_STATE)
for F in "$D/native-esim/0001-TeleService-native-esim.patch" "$D/native-esim/0002-TeleService-let-an-accepted-shared-SIM-switch-finish.patch"; do
  [ -e "packages/services/Telephony/.git" ] && [ -f "$F" ] || continue
  S=$(sed -n 's/^Subject: \(\[PATCH[^]]*\] \)\{0,1\}//p' "$F" | head -1)
  git -C packages/services/Telephony log --format=%s -500 | grep -qF -- "$S" && continue
  if ! git -C packages/services/Telephony -c user.name=malachite -c user.email=malachite@localhost am -q "$PWD/$F" >/dev/null 2>&1; then
    git -C packages/services/Telephony am --abort >/dev/null 2>&1
    echo "malachite-patch-failed: $F does not apply to packages/services/Telephony"
    exit 0
  fi
done
F="$D/native-esim/0002-Settings-native-esim.patch"
if [ -e "packages/apps/Settings/.git" ] && [ -f "$F" ]; then
  S=$(sed -n 's/^Subject: \(\[PATCH[^]]*\] \)\{0,1\}//p' "$F" | head -1)
  if ! git -C packages/apps/Settings log --format=%s -500 | grep -qF -- "$S"; then
    if ! git -C packages/apps/Settings -c user.name=malachite -c user.email=malachite@localhost am -q "$PWD/$F" >/dev/null 2>&1; then
      git -C packages/apps/Settings am --abort >/dev/null 2>&1
      echo "malachite-patch-failed: $F does not apply to packages/apps/Settings"
      exit 0
    fi
  fi
fi
exit 0
