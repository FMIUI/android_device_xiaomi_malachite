/*
 * Copyright (C) 2021 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

#include <aidl/android/hardware/power/BnPower.h>
#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/unique_fd.h>
#include <fcntl.h>
#include <sys/ioctl.h>

#include <condition_variable>
#include <mutex>
#include <chrono>
#include <thread>

#define SET_CUR_VALUE 0
#define TOUCH_DOUBLETAP_MODE 14
#define TOUCH_MAGIC 't'
#define TOUCH_IOC_SETMODE _IO(TOUCH_MAGIC, SET_CUR_VALUE)
#define TOUCH_DEV_PATH "/dev/xiaomi-touch"
#define TOUCH_ID 0
// xiaomi_touch_dev_ioctl() copies this many ints from userspace on every call.
#define TOUCH_BUF_SIZE 256

namespace aidl {
namespace google {
namespace hardware {
namespace power {
namespace impl {
namespace pixel {

// The touch IC ignores mode changes until its firmware is up (goodix_ts_core: "initialization
// not completed, return"), and the framework sends this once, early at boot. The command was
// lost then and double tap to wake stayed off until the switch was toggled. Send it again a
// few times; a newer call cancels the pending ones.
static void sendTouchDoubleTap(bool enabled) {
    ::android::base::unique_fd fd(open(TOUCH_DEV_PATH, O_RDWR | O_CLOEXEC));
    if (fd < 0) {
        PLOG(ERROR) << "Failed to open " << TOUCH_DEV_PATH;
        return;
    }
    int arg[TOUCH_BUF_SIZE] = {TOUCH_ID, TOUCH_DOUBLETAP_MODE, enabled ? 1 : 0};
    if (ioctl(fd, TOUCH_IOC_SETMODE, &arg) < 0) {
        PLOG(ERROR) << "Failed to set double tap to wake";
    }
}

// Keep at most one retry worker. Serialize the generation check and the
// actual ioctl with immediate updates so a stale retry cannot win the race.
struct DoubleTapState {
    std::mutex lock;
    std::condition_variable changed;
    unsigned long long generation = 0;
    bool enabled = false;
    bool running = false;
};

static void retryDoubleTap(DoubleTapState* state) {
    std::unique_lock<std::mutex> guard(state->lock);
    for (;;) {
        const auto generation = state->generation;
        for (int delay : {5, 10, 15, 30}) {
            if (state->changed.wait_for(guard, std::chrono::seconds(delay), [&] {
                    return state->generation != generation;
                })) break;
            sendTouchDoubleTap(state->enabled);
        }
        if (state->generation == generation) {
            state->running = false;
            return;
        }
    }
}

static void setTouchDoubleTap(bool enabled) {
    // HAL process lifetime. A detached worker can outlive static destruction.
    static auto* const state = new DoubleTapState;
    std::lock_guard<std::mutex> guard(state->lock);
    ++state->generation;
    state->enabled = enabled;
    sendTouchDoubleTap(enabled);
    if (state->running) {
        state->changed.notify_one();
    } else {
        state->running = true;
        std::thread(retryDoubleTap, state).detach();
    }
}

using ::aidl::android::hardware::power::Mode;

bool isDeviceSpecificModeSupported(Mode type, bool* _aidl_return) {
    switch (type) {
        case Mode::DOUBLE_TAP_TO_WAKE:
            *_aidl_return = true;
            return true;
        default:
            return false;
    }
}

bool setDeviceSpecificMode(Mode type, bool enabled) {
    switch (type) {
        case Mode::DOUBLE_TAP_TO_WAKE: {
            setTouchDoubleTap(enabled);
            return true;
        }
        default:
            return false;
    }
}

}  // namespace pixel
}  // namespace impl
}  // namespace power
}  // namespace hardware
}  // namespace google
}  // namespace aidl
