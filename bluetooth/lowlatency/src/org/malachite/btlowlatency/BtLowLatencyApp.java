/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.malachite.btlowlatency;

import android.app.Application;
import android.util.Log;

public class BtLowLatencyApp extends Application {
    private static final String TAG = "MalachiteBtLL";
    private LowLatencyController mController;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            mController = new LowLatencyController(this);
            mController.start();
        } catch (Throwable t) {
            Log.e(TAG, "failed to start Bluetooth low-latency controller", t);
        }
    }
}
