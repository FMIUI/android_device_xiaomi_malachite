/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.malachite.color;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** Re-applies saved Expert colour settings on boot only if the user customized them. */
public class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "MalachiteColor";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            return;
        }
        ColorPrefs prefs = new ColorPrefs(context);
        if (!prefs.isCustomized()) {
            return;
        }
        final PendingResult pending = goAsync();
        new Thread(() -> {
            try {
                DisplayFeatureClient client = new DisplayFeatureClient(context);
                if (client.isAvailable()) {
                    client.applyAll(prefs);
                    Log.i(TAG, "Restored saved Expert colour settings");
                }
            } finally {
                pending.finish();
            }
        }).start();
    }
}
