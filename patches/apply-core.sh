#!/bin/bash
# Idempotent core fixes the malachite blobs need on Android 17. Re-run on every build.
set -e
D=device/xiaomi/malachite/patches
interfaces=frameworks/hardware/interfaces
check_displayservice() {
    local file
    for file in Android.bp types.hal IEventCallback.hal IDisplayService.hal IDisplayEventReceiver.hal; do
        if [ ! -s "$1/1.0/$file" ]; then
            echo "malachite: incomplete displayservice at $1 (missing or empty 1.0/$file)" >&2
            return 1
        fi
    done
}
if [ ! -d "$interfaces/displayservice" ]; then
    stage=$(mktemp -d "$interfaces/.malachite.XXXXXXXX")
    trap 'rm -rf -- "$stage"' EXIT
    tar -C "$stage" -xzf "$D/displayservice.tar.gz"
    check_displayservice "$stage/displayservice"
    # Another build may have installed the same directory in the meantime.
    mv -T "$stage/displayservice" "$interfaces/displayservice" || check_displayservice "$interfaces/displayservice"
fi
check_displayservice "$interfaces/displayservice"
H=system/tools/hidl/build/hidl_interface.go
if [ -f "$H" ] && ! grep -q '"android.frameworks.displayservice@1.0"' "$H"; then
python3 - "$H" <<'PY'
import sys
p = sys.argv[1]; s = open(p).read()
anchor = """	"android.frameworks.sensorservice@1.0":         true,"""; line = """	"android.frameworks.displayservice@1.0":         true,"""
i = s.find(anchor)
if i < 0: sys.exit("malachite: hidl allowlist anchor not found")
j = s.index("\n", i) + 1
open(p, "w").write(s[:j] + line + "\n" + s[j:])
PY
fi
# Android 17 forbids native_app_zygote from finding vendor services, but MediaTek's Mali rule grants it to all domains.
Z=system/sepolicy/private/native_app_zygote.te
if [ -f "$Z" ] && ! grep -q "malachite: mali" "$Z"; then
python3 - "$Z" <<'PY2'
import sys
p = sys.argv[1]; s = open(p).read()
old = "  -webviewupdate_service\n}:service_manager find;"
new = "  -webviewupdate_service\n  -hal_service_type  # malachite: mali\n}:service_manager find;"
if old not in s: sys.exit("malachite: native_app_zygote neverallow not found")
open(p, "w").write(s.replace(old, new, 1))
PY2
fi
exit 0
