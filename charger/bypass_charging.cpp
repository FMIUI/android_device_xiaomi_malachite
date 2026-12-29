/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

/*
 * Bypass charging: the phone runs from the charger and the battery rests.
 *
 * Runs only while the switch in Settings > Battery is on. smart_chg takes
 * bit 0 = on/off, bits 1-15 = function, bits 16+ = value; function 1 is
 * Xiaomi's charge limit, and with value 0 it stops charging at any level while
 * the charger keeps powering the system. The values 3 and 2 were first used
 * for this by Malachite Essential (https://github.com/Jeyemz626/Malachite-Essential).
 *
 * Exits, and lets the battery charge again, as soon as the charger is
 * unplugged. Otherwise the next charge, maybe overnight, would do nothing.
 */

#define LOG_TAG "malachite_bypass"

#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/parseint.h>
#include <android-base/strings.h>
#include <android-base/unique_fd.h>

#include <cutils/uevent.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>

#include <string>

namespace {

constexpr char kSmartChgPath[] = "/sys/class/power_supply/battery/smart_chg";
constexpr char kCapacityPath[] = "/sys/class/power_supply/battery/capacity";
constexpr char kUsbOnlinePath[] = "/sys/class/power_supply/usb/online";

constexpr char kHold[] = "3";
constexpr char kCharge[] = "2";

// Below this the battery always charges.
constexpr int kMinLevel = 20;
// Charge this much above it before holding again.
constexpr int kResumeMargin = 2;

constexpr int kPollMs = 10 * 1000;
constexpr int kUeventBufferSize = 64 * 1024;
// Read "unplugged" twice before giving up, a charger can renegotiate.
constexpr int kUnplugConfirmMs = 2 * 1000;

int ReadInt(const char* path, int fallback) {
    std::string content;
    int value;
    if (!android::base::ReadFileToString(path, &content) ||
        !android::base::ParseInt(android::base::Trim(content), &value)) {
        PLOG(ERROR) << "Cannot read " << path;
        return fallback;
    }
    return value;
}

bool Write(const char* value) {
    if (!android::base::WriteStringToFile(value, kSmartChgPath)) {
        PLOG(ERROR) << "Cannot write " << value << " to " << kSmartChgPath;
        return false;
    }
    return true;
}

bool IsPlugged() {
    if (ReadInt(kUsbOnlinePath, 0) > 0) return true;
    poll(nullptr, 0, kUnplugConfirmMs);
    return ReadInt(kUsbOnlinePath, 0) > 0;
}

}  // namespace

int main() {
    android::base::unique_fd uevents(uevent_open_socket(kUeventBufferSize, true));
    if (uevents.get() < 0 || fcntl(uevents.get(), F_SETFL, O_NONBLOCK) != 0) {
        PLOG(WARNING) << "No uevents, polling only";
        uevents.reset();
    }

    bool holding = false;
    while (IsPlugged()) {
        const int level = ReadInt(kCapacityPath, 0);
        const bool hold = level >= (holding ? kMinLevel : kMinLevel + kResumeMargin);
        if (hold != holding) {
            if (!Write(hold ? kHold : kCharge)) break;
            holding = hold;
            LOG(INFO) << (hold ? "Holding at " : "Charging from ") << level;
        }

        pollfd fd = {.fd = uevents.get(), .events = POLLIN, .revents = 0};
        if (poll(&fd, 1, kPollMs) > 0) {
            char message[4096];
            while (uevent_kernel_multicast_recv(uevents.get(), message, sizeof(message)) > 0) {
            }
        }
    }

    Write(kCharge);
    LOG(INFO) << "Off";
    return 0;
}
