#!/bin/bash
# Android 17's SurfaceFlinger ignores ro.surface_flinger.has_dolby_vision, so players never
# pick Dolby Vision. Apply the patch that restores it to frameworks/native on every build.
# Skipped (with a warning, build continues) if this ROM already has it or it does not apply.
F=device/xiaomi/malachite/patches/frameworks/native/0001-surfaceflinger-report-Dolby-Vision-when-the-device-d.patch
T=frameworks/native
[ -e "$T/.git" ] && [ -f "$F" ] || exit 0
S=$(sed -n 's/^Subject: \(\[PATCH[^]]*\] \)\{0,1\}//p' "$F" | head -1)
git -C "$T" log --format=%s -500 | grep -qF -- "$S" && exit 0
git -C "$T" apply --check -R "$PWD/$F" >/dev/null 2>&1 && exit 0
if ! git -C "$T" -c user.name=malachite -c user.email=malachite@localhost am -q "$PWD/$F" >/dev/null 2>&1; then
  git -C "$T" am --abort >/dev/null 2>&1
  echo "dolby-vision-patch-skipped"
fi
exit 0
