/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.malachite.color;

import android.content.Context;
import android.content.SharedPreferences;

/** Stores Display Expert calibration in device-protected storage for boot restore. */
final class ColorPrefs {
    private static final String PREF_NAME = "malachite_color_expert";
    private static final String KEY_CUSTOMIZED = "customized";

    private final SharedPreferences mPrefs;

    ColorPrefs(Context context) {
        Context dps = context.isDeviceProtectedStorage()
                ? context : context.createDeviceProtectedStorageContext();
        mPrefs = dps.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    private static String keyFor(int cookie) {
        return "cookie_" + cookie;
    }

    static int defaultFor(int cookie) {
        switch (cookie) {
            case DisplayFeatureClient.COOKIE_GAMUT:
                return DisplayFeatureClient.GAMUT_DEFAULT;
            case DisplayFeatureClient.COOKIE_R:
            case DisplayFeatureClient.COOKIE_G:
            case DisplayFeatureClient.COOKIE_B:
                return DisplayFeatureClient.RGB_DEFAULT;
            case DisplayFeatureClient.COOKIE_HUE:
                return DisplayFeatureClient.HUE_DEFAULT;
            case DisplayFeatureClient.COOKIE_SATURATION:
                return DisplayFeatureClient.SAT_DEFAULT;
            case DisplayFeatureClient.COOKIE_VALUE:
                return DisplayFeatureClient.VAL_DEFAULT;
            case DisplayFeatureClient.COOKIE_CONTRAST:
                return DisplayFeatureClient.CONTRAST_DEFAULT;
            case DisplayFeatureClient.COOKIE_GAMMA:
                return DisplayFeatureClient.GAMMA_DEFAULT;
            default:
                return 0;
        }
    }

    int get(int cookie) {
        return mPrefs.getInt(keyFor(cookie), defaultFor(cookie));
    }

    void set(int cookie, int value) {
        mPrefs.edit()
                .putInt(keyFor(cookie), value)
                .putBoolean(KEY_CUSTOMIZED, !areAllDefaultsAfter(cookie, value))
                .apply();
    }

    boolean isCustomized() {
        return mPrefs.getBoolean(KEY_CUSTOMIZED, false);
    }

    boolean areAllDefaults() {
        for (int c = DisplayFeatureClient.COOKIE_GAMUT;
                c <= DisplayFeatureClient.COOKIE_GAMMA; c++) {
            if (get(c) != defaultFor(c)) {
                return false;
            }
        }
        return true;
    }

    private boolean areAllDefaultsAfter(int updatedCookie, int updatedValue) {
        for (int c = DisplayFeatureClient.COOKIE_GAMUT;
                c <= DisplayFeatureClient.COOKIE_GAMMA; c++) {
            int v = (c == updatedCookie) ? updatedValue : get(c);
            if (v != defaultFor(c)) {
                return false;
            }
        }
        return true;
    }

    void resetAll() {
        mPrefs.edit().clear().apply();
    }
}
