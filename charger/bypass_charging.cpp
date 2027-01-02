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
 * the charger keeps powering the system (mtk_charger_framework sets
 * smart_soclmt=1 and calls charger_dev_enable(chg1_dev, 0), leaving the USB
 * power path enabled). The values 3 and 2 were first used for this by
 * Malachite Essential (https://github.com/Jeyemz626/Malachite-Essential).
 *
 * Exits, and lets the battery charge again, as soon as the charger is
 * unplugged or SIGTERM/SIGINT arrives.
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
#include <signal.h>
#include <sys/socket.h>
#include <unistd.h>

#include <string>

namespace {

constexpr char kSmartChgPath[] = "/sys/class/power_supply/battery/smart_chg";
constexpr char kInputSuspendPath[] = "/sys/class/power_supply/battery/input_suspend";
constexpr char kCapacityPath[] = "/sys/class/power_supply/battery/capacity";
constexpr char kStatusPath[] = "/sys/class/power_supply/battery/status";
constexpr char kCurrentNowPath[] = "/sys/class/power_supply/battery/current_now";
constexpr char kVoltageNowPath[] = "/sys/class/power_supply/battery/voltage_now";
constexpr char kUsbOnlinePath[] = "/sys/class/power_supply/usb/online";
constexpr char kAcOnlinePath[] = "/sys/class/power_supply/ac/online";

constexpr char kHold[] = "3";
constexpr char kCharge[] = "2";
constexpr int kSmartChgSocLimitBit = 1 << 1;

// Below this the battery always charges.
constexpr int kMinLevel = 20;
// Charge this much above it before holding again.
constexpr int kResumeMargin = 2;

constexpr int kPollMs = 10 * 1000;
constexpr int kUeventBufferSize = 64 * 1024;
// Read "unplugged" twice before giving up, a charger can renegotiate.
constexpr int kUnplugConfirmMs = 2 * 1000;

volatile sig_atomic_t g_stop = 0;

void HandleSignal(int) {
    g_stop = 1;
}

bool ReadIntOptional(const char* path, int* out) {
    std::string content;
    if (!android::base::ReadFileToString(path, &content)) return false;
    return android::base::ParseInt(android::base::Trim(content), out);
}

int ReadInt(const char* path, int fallback) {
    int value;
    if (!ReadIntOptional(path, &value)) {
        PLOG(ERROR) << "Cannot read " << path;
        return fallback;
    }
    return value;
}

std::string ReadStrOptional(const char* path) {
    std::string content;
    if (!android::base::ReadFileToString(path, &content)) return "?";
    return android::base::Trim(content);
}

bool WritePath(const char* path, const char* value) {
    if (!android::base::WriteStringToFile(value, path)) {
        PLOG(ERROR) << "Cannot write " << value << " to " << path;
        return false;
    }
    return true;
}

bool WriteSmartChg(const char* value) {
    return WritePath(kSmartChgPath, value);
}

bool AnyOnline() {
    int online = 0;
    if (ReadIntOptional(kUsbOnlinePath, &online) && online > 0) return true;
    if (ReadIntOptional(kAcOnlinePath, &online) && online > 0) return true;
    return false;
}

bool IsPlugged() {
    if (AnyOnline()) return true;
    if (g_stop) return false;
    poll(nullptr, 0, kUnplugConfirmMs);
    if (g_stop) return false;
    return AnyOnline();
}

void LogTelemetry(const char* event, int level) {
    int smart_chg = -1;
    int input_suspend = -1;
    int usb_online = -1;
    int ac_online = -1;
    ReadIntOptional(kSmartChgPath, &smart_chg);
    ReadIntOptional(kInputSuspendPath, &input_suspend);
    ReadIntOptional(kUsbOnlinePath, &usb_online);
    ReadIntOptional(kAcOnlinePath, &ac_online);
    LOG(INFO) << event << " soc=" << level
              << " status=" << ReadStrOptional(kStatusPath)
              << " current_now=" << ReadStrOptional(kCurrentNowPath)
              << " voltage_now=" << ReadStrOptional(kVoltageNowPath)
              << " smart_chg=" << smart_chg
              << " input_suspend=" << input_suspend
              << " usb_online=" << usb_online
              << " ac_online=" << ac_online;
}

void EnsureHoldState(int level) {
    int input_suspend = 0;
    if (ReadIntOptional(kInputSuspendPath, &input_suspend) && input_suspend > 0) {
        LOG(WARNING) << "input_suspend=" << input_suspend
                     << " disconnects USB powerpath; clearing to 0";
        WritePath(kInputSuspendPath, "0");
    }
    int smart_chg = 0;
    if (ReadIntOptional(kSmartChgPath, &smart_chg) &&
        (smart_chg & kSmartChgSocLimitBit) == 0) {
        LOG(WARNING) << "smart_chg=" << smart_chg
                     << " lost bypass bit; re-applying " << kHold;
        WriteSmartChg(kHold);
        LogTelemetry("Re-applied hold", level);
    }
}

}  // namespace

int main() {
    struct sigaction sa = {};
    sa.sa_handler = HandleSignal;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGTERM, &sa, nullptr);
    sigaction(SIGINT, &sa, nullptr);

    android::base::unique_fd uevents(uevent_open_socket(kUeventBufferSize, true));
    if (uevents.get() < 0 || fcntl(uevents.get(), F_SETFL, O_NONBLOCK) != 0) {
        PLOG(WARNING) << "No uevents, polling only";
        uevents.reset();
    }

    bool holding = false;
    while (!g_stop && IsPlugged()) {
        const int level = ReadInt(kCapacityPath, 0);
        const bool hold = level >= (holding ? kMinLevel : kMinLevel + kResumeMargin);
        if (hold != holding) {
            if (hold) {
                int input_suspend = 0;
                if (ReadIntOptional(kInputSuspendPath, &input_suspend) && input_suspend > 0) {
                    LOG(WARNING) << "Clearing input_suspend=" << input_suspend
                                 << " before enabling bypass";
                    WritePath(kInputSuspendPath, "0");
                }
            }
            if (!WriteSmartChg(hold ? kHold : kCharge)) break;
            holding = hold;
            LogTelemetry(hold ? "Holding" : "Charging", level);
        } else if (holding) {
            EnsureHoldState(level);
        }

        pollfd fd = {.fd = uevents.get(), .events = POLLIN, .revents = 0};
        if (poll(&fd, 1, kPollMs) > 0) {
            char message[4096];
            while (uevent_kernel_multicast_recv(uevents.get(), message, sizeof(message)) > 0) {
            }
        }
    }

    WriteSmartChg(kCharge);
    LOG(INFO) << "Off";
    return 0;
}
