/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

#define LOG_TAG "vendor.lineage.touch-service.malachite"

#include "HighTouchPollingRate.h"

#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/unique_fd.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <cstdint>
#include <cstring>
#include <sys/ioctl.h>
#include <unistd.h>

#include <chrono>
#include <thread>

#include "mi_disp.h"

using ::android::base::unique_fd;
using ::android::base::WriteStringToFile;
using namespace std::chrono_literals;

namespace aidl {
namespace vendor {
namespace lineage {
namespace touch {

namespace {

// Goodix GT9916R report rate switch (command 0xC0): any value but "0" asks for the high rate,
// "0" for the default 240 Hz.
constexpr char kReportRatePath[] = "/sys/devices/platform/goodix_ts.0/goodix_ts_report_rate";
constexpr char kDispFeaturePath[] = "/dev/mi_display/disp_feature";

// Xiaomi touch mode interface. Stock's 480 Hz is the game mode: the stock gt9916r driver
// answers Touch_Game_Mode = 1 with command 0xC1 ("open 480Hz cmd in gamemode") and 0 with
// 0xC1 0. 0xC0 alone measures about 333 Hz.
constexpr char kTouchDevPath[] = "/dev/xiaomi-touch";
constexpr int kTouchMagic = 't';
constexpr int kSetCurValue = 0;
constexpr int kTouchId = 0;
constexpr int kTouchGameMode = 0;
// xiaomi_touch_dev_ioctl() copies this many ints from userspace on every call.
constexpr int kTouchBufSize = 256;
#define TOUCH_IOC_SET_CUR_VALUE _IO(kTouchMagic, kSetCurValue)

// The driver resets the IC without telling userspace: on the firmware's reset requests
// (goodix_ts_request_handle) and in ESD recovery (goodix_ts_esd_work power-cycles it).
// Neither restores the rate, so while the screen is on it is sent again this often.
constexpr auto kResendInterval = 5s;

bool writeReportRate(bool high) {
    if (!WriteStringToFile(high ? "1" : "0", kReportRatePath)) {
        PLOG(ERROR) << "Failed to write " << kReportRatePath;
        return false;
    }
    return true;
}

bool setGameMode(bool on) {
    unique_fd fd(open(kTouchDevPath, O_RDWR | O_CLOEXEC));
    if (fd < 0) {
        PLOG(ERROR) << "Failed to open " << kTouchDevPath;
        return false;
    }
    int buf[kTouchBufSize] = {kTouchId, kTouchGameMode, on ? 1 : 0};
    if (ioctl(fd.get(), TOUCH_IOC_SET_CUR_VALUE, &buf) < 0) {
        PLOG(ERROR) << "Failed to set the touch game mode";
        return false;
    }
    return true;
}

// Both commands: 0xC1 gives 480 Hz; 0xC0 keeps the report rate switch in step with it.
bool applyRate(bool high) {
    bool reportRate = writeReportRate(high);
    bool gameMode = setGameMode(high);
    return reportRate || gameMode;
}

}  // anonymous namespace

HighTouchPollingRate::HighTouchPollingRate()
    : mWake(eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC)) {
    std::thread([this] { reapplyWhileDisplayOn(); }).detach();
}

ndk::ScopedAStatus HighTouchPollingRate::getEnabled(bool* _aidl_return) {
    // The driver reports its last request, not the IC's state, so report ours.
    std::lock_guard<std::mutex> lock(mLock);
    *_aidl_return = mEnabled;
    return ndk::ScopedAStatus::ok();
}

ndk::ScopedAStatus HighTouchPollingRate::setEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(mLock);
    if (!applyRate(enabled)) {
        return ndk::ScopedAStatus::fromExceptionCode(EX_UNSUPPORTED_OPERATION);
    }
    if (mEnabled != enabled && mWake.get() >= 0) {
        // Publish while holding mLock. The worker takes the same lock before
        // deciding whether to arm a timer. EAGAIN means a wake is pending.
        uint64_t one = 1;
        if (TEMP_FAILURE_RETRY(write(mWake.get(), &one, sizeof(one))) < 0 && errno != EAGAIN) {
            PLOG(ERROR) << "Cannot signal touch rate change";
        }
    }
    mEnabled = enabled;
    return ndk::ScopedAStatus::ok();
}

// The driver resets the IC whenever the display turns on (goodix_ts_resume_work, queued on the
// same display power event), on firmware reset requests and in ESD recovery, and never restores
// the rate. Send it again after each display-on and every kResendInterval while the display is
// on. Nothing is sent while the display is off and the IC sleeps.
void HighTouchPollingRate::reapplyWhileDisplayOn() {
    unique_fd fd(open(kDispFeaturePath, O_RDWR | O_CLOEXEC));
    if (fd < 0) {
        PLOG(ERROR) << "Failed to open " << kDispFeaturePath;
        return;
    }

    disp_event_req req = {};
    req.base.flag = 0;
    req.base.disp_id = MI_DISP_PRIMARY;
    req.type = MI_DISP_EVENT_POWER;
    if (ioctl(fd.get(), MI_DISP_IOCTL_REGISTER_EVENT, &req) < 0) {
        PLOG(ERROR) << "Failed to register for display power events";
        return;
    }

    pollfd fds[] = {{fd.get(), POLLIN, 0}, {mWake.get(), POLLIN, 0}};
    char buf[1024];
    bool screenOn = true;
    // Track reset windows even while disabled, without scheduling a wake.
    using Clock = std::chrono::steady_clock;
    auto resumed = Clock::now();
    int stage = 2;
    auto periodic = resumed + kResendInterval;
    while (true) {
        bool enabled;
        {
            std::lock_guard<std::mutex> lock(mLock);
            enabled = mEnabled;
        }
        int timeout = -1;
        if (screenOn && (enabled || mWake.get() < 0)) {
            auto due = stage == 0 ? resumed + 500ms :
                       stage == 1 ? resumed + 1500ms : periodic;
            auto left = std::chrono::ceil<std::chrono::milliseconds>(due - Clock::now());
            timeout = left.count() > 0 ? static_cast<int>(left.count()) : 0;
        }
        int ret = poll(fds, 2, timeout);
        if (ret < 0) {
            if (errno == EINTR) continue;
            PLOG(ERROR) << "Display poll failed";
            return;
        }
        if ((fds[0].revents | fds[1].revents) & (POLLERR | POLLHUP | POLLNVAL)) {
            LOG(ERROR) << "Touch rate event channel closed";
            return;
        }
        if (fds[1].revents & POLLIN) {
            uint64_t count;
            if (TEMP_FAILURE_RETRY(read(mWake.get(), &count, sizeof(count))) < 0 &&
                errno != EAGAIN) return;
            // setEnabled already sent the current rate.
            periodic = Clock::now() + kResendInterval;
            if (Clock::now() >= resumed + 1500ms) stage = 2;
        }
        if (fds[0].revents & POLLIN) {
            ssize_t size = TEMP_FAILURE_RETRY(read(fd.get(), buf, sizeof(buf)));
            if (size < 0 && errno == EAGAIN) continue;
            if (size <= 0) {
                LOG(ERROR) << "Display read failed or reached EOF";
                return;
            }
            // The length includes the header. The last power event wins.
            size_t left = static_cast<size_t>(size);
            const char* cursor = buf;
            while (left >= sizeof(disp_event)) {
                disp_event event;
                memcpy(&event, cursor, sizeof(event));
                if (event.length < sizeof(event) || event.length > left) break;
                if (event.type == MI_DISP_EVENT_POWER && event.length > sizeof(event)) {
                    screenOn = cursor[sizeof(event)] == MI_DISP_POWER_ON;
                    resumed = Clock::now();
                    stage = screenOn ? 0 : 2;
                }
                cursor += event.length;
                left -= event.length;
            }
        }
        if (ret != 0 || !screenOn) continue;
        std::lock_guard<std::mutex> lock(mLock);
        if (mEnabled) applyRate(true);
        if (stage < 2) ++stage;
        periodic = Clock::now() + kResendInterval;
    }
}

}  // namespace touch
}  // namespace lineage
}  // namespace vendor
}  // namespace aidl
