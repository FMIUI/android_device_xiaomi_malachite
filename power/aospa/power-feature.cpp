/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

// PenguinOS (AOSPA) sends the double tap to wake setting to vendor.aospa.power, not to
// the power HAL's Mode::DOUBLE_TAP_TO_WAKE. Switch the touch IC's gesture there too.

#include <aidl/vendor/aospa/power/Feature.h>
#include <android-base/logging.h>
#include <android-base/unique_fd.h>
#include <fcntl.h>
#include <sys/ioctl.h>

#define SET_CUR_VALUE 0
#define TOUCH_DOUBLETAP_MODE 14
#define TOUCH_MAGIC 't'
#define TOUCH_IOC_SETMODE _IO(TOUCH_MAGIC, SET_CUR_VALUE)
#define TOUCH_DEV_PATH "/dev/xiaomi-touch"
#define TOUCH_ID 0
// xiaomi_touch_dev_ioctl() copies this many ints from userspace on every call.
#define TOUCH_BUF_SIZE 256

namespace aidl {
namespace vendor {
namespace aospa {
namespace power {

bool setDeviceSpecificFeature(Feature feature, bool enabled) {
    switch (feature) {
        case Feature::DOUBLE_TAP: {
            ::android::base::unique_fd fd(open(TOUCH_DEV_PATH, O_RDWR | O_CLOEXEC));
            if (fd < 0) {
                PLOG(ERROR) << "Failed to open " << TOUCH_DEV_PATH;
                return true;
            }
            int arg[TOUCH_BUF_SIZE] = {TOUCH_ID, TOUCH_DOUBLETAP_MODE, enabled ? 1 : 0};
            if (ioctl(fd, TOUCH_IOC_SETMODE, &arg) < 0) {
                PLOG(ERROR) << "Failed to set double tap to wake";
            }
            return true;
        }
        default:
            return false;
    }
}

}  // namespace power
}  // namespace aospa
}  // namespace vendor
}  // namespace aidl
