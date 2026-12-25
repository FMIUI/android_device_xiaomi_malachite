/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.malachite.color;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Log;

/**
 * Thin binder client for vendor.xiaomi.hardware.displayfeature_aidl.IDisplayFeature/default.
 * Transaction code and payload match BpDisplayFeature::setFeature(displayId, caseId, modeId, cookie).
 */
final class DisplayFeatureClient {
    private static final String TAG = "MalachiteColor";
    private static final String SERVICE_NAME =
            "vendor.xiaomi.hardware.displayfeature_aidl.IDisplayFeature/default";
    private static final String DESCRIPTOR =
            "vendor.xiaomi.hardware.displayfeature_aidl.IDisplayFeature";
    private static final int TRANSACTION_SET_FEATURE = 7;

    // From HyperOS DisplayFeatureManagerService::setExpertScreenMode()
    static final int CASE_EXPERT_MODE = 26; // 0x1a

    // From HyperOS ExpertData$Cookie
    static final int COOKIE_GAMUT = 0;
    static final int COOKIE_R = 1;
    static final int COOKIE_G = 2;
    static final int COOKIE_B = 3;
    static final int COOKIE_HUE = 4;
    static final int COOKIE_SATURATION = 5;
    static final int COOKIE_VALUE = 6;
    static final int COOKIE_CONTRAST = 7;
    static final int COOKIE_GAMMA = 8;
    static final int COOKIE_RESTORE = 9;

    // Validated bounds from DisplayEffectBase::ExpertParamValidCheck()
    static final int GAMUT_SRGB = 1;
    static final int GAMUT_P3 = 2;

    static final int RGB_MIN = 50;
    static final int RGB_MAX = 255;
    static final int RGB_DEFAULT = 255;

    static final int HUE_MIN = -180;
    static final int HUE_MAX = 180;
    static final int HUE_DEFAULT = 0;

    static final int SAT_MIN = -50;
    static final int SAT_MAX = 50;
    static final int SAT_DEFAULT = 0;

    static final int VAL_MIN = -255;
    static final int VAL_MAX = 255;
    static final int VAL_DEFAULT = 0;

    static final int CONTRAST_MIN = -100;
    static final int CONTRAST_MAX = 100;
    static final int CONTRAST_DEFAULT = 0;

    static final int GAMMA_MIN = 170;
    static final int GAMMA_MAX = 270;
    static final int GAMMA_DEFAULT = 220;

    static final int GAMUT_DEFAULT = GAMUT_P3;

    private IBinder mService;

    boolean isAvailable() {
        return getService() != null;
    }

    private synchronized IBinder getService() {
        if (mService != null && mService.isBinderAlive()) {
            return mService;
        }
        mService = ServiceManager.checkService(SERVICE_NAME);
        return mService;
    }

    synchronized boolean setExpert(int cookie, int value) {
        IBinder binder = getService();
        if (binder == null) {
            Log.w(TAG, "DisplayFeature AIDL service not found: " + SERVICE_NAME);
            return false;
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(0); // displayId = primary
            data.writeInt(CASE_EXPERT_MODE);
            data.writeInt(value);
            data.writeInt(cookie);
            boolean ok = binder.transact(TRANSACTION_SET_FEATURE, data, reply, 0);
            if (!ok) {
                Log.w(TAG, "transact failed for cookie=" + cookie + " value=" + value);
                return false;
            }
            reply.readException();
            return true;
        } catch (RemoteException | RuntimeException e) {
            Log.e(TAG, "setExpert failed cookie=" + cookie + " value=" + value, e);
            mService = null;
            return false;
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    boolean restoreDefaults() {
        return setExpert(COOKIE_RESTORE, 0);
    }

    void applyAll(ColorPrefs prefs) {
        setExpert(COOKIE_GAMUT, prefs.get(COOKIE_GAMUT));
        setExpert(COOKIE_R, prefs.get(COOKIE_R));
        setExpert(COOKIE_G, prefs.get(COOKIE_G));
        setExpert(COOKIE_B, prefs.get(COOKIE_B));
        setExpert(COOKIE_HUE, prefs.get(COOKIE_HUE));
        setExpert(COOKIE_SATURATION, prefs.get(COOKIE_SATURATION));
        setExpert(COOKIE_VALUE, prefs.get(COOKIE_VALUE));
        setExpert(COOKIE_CONTRAST, prefs.get(COOKIE_CONTRAST));
        setExpert(COOKIE_GAMMA, prefs.get(COOKIE_GAMMA));
    }
}
