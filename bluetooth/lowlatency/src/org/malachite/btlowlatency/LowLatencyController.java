/*
 * SPDX-FileCopyrightText: 2026 The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.malachite.btlowlatency;

import android.app.ActivityTaskManager;
import android.app.TaskStackListener;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothCodecStatus;
import android.bluetooth.BluetoothCodecType;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Watches the foreground task and active A2DP device. When a game starts and
 * the active Bluetooth audio device has low-latency mode enabled in Settings,
 * switches that device to SBC immediately in the background and restores its
 * previous codec after exiting the game.
 *
 * Game detection uses both ApplicationInfo.CATEGORY_GAME (and legacy
 * FLAG_IS_GAME) and GameSpace's Settings.System "gamespace_game_list" when
 * present, so user-added games work automatically.
 */
final class LowLatencyController {
    private static final String TAG = "MalachiteBtLL";

    /** Settings.Secure key storing comma-separated uppercase BT MAC addresses. */
    static final String KEY_LOW_LATENCY_DEVICES = "malachite_bt_low_latency_devices";
    /** Settings.System key written by GameSpace ("pkg=mode;pkg2=mode2"). */
    private static final String KEY_GAMESPACE_GAME_LIST = "gamespace_game_list";

    private static final String PREFS_NAME = "bt_low_latency_state";
    private static final String PREF_PREFIX = "dev_";

    private static final long EXIT_DEBOUNCE_MS = 2000;
    private static final long SCREEN_OFF_DEBOUNCE_MS = 3000;
    private static final long CODEC_RETRY_MS = 500;
    private static final int MAX_CODEC_RETRIES = 3;

    private final Context mContext;
    private final ContentResolver mResolver;
    private final PackageManager mPm;
    private final Handler mHandler;
    private final SharedPreferences mPrefs;
    private final BluetoothAdapter mAdapter;

    private BluetoothA2dp mA2dp;
    private BluetoothDevice mLowLatencyAllowedDevice;
    private String mLowLatencyAllowedMac;
    private final Set<String> mEnabledMacs = new HashSet<>();
    private final Set<String> mGameSpacePkgs = new HashSet<>();
    private final Map<String, Boolean> mCategoryGameCache = new HashMap<>();
    private final Map<String, SavedCodec> mSavedCodecs = new HashMap<>();
    private final Map<String, Integer> mRetryCounts = new HashMap<>();

    private boolean mScreenOn = true;
    private boolean mForegroundGame = false;
    private boolean mLowLatencyActive = false;

    private final Object mFgLock = new Object();
    private boolean mFgPending;
    private final Runnable mUpdateForeground = this::updateForeground;
    private final Runnable mExitLowLatency = this::exitLowLatency;
    private final Runnable mRetryApply = this::applyForActiveDevice;

    LowLatencyController(Context context) {
        mContext = context;
        mResolver = context.getContentResolver();
        mPm = context.getPackageManager();
        mPrefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        BluetoothManager bm = context.getSystemService(BluetoothManager.class);
        mAdapter = bm != null ? bm.getAdapter() : null;

        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
    }

    void start() {
        mHandler.post(() -> {
            loadSavedCodecs();
            loadEnabledDevices();
            loadGameSpacePackages();

            PowerManager pm = mContext.getSystemService(PowerManager.class);
            mScreenOn = pm == null || pm.isInteractive();

            registerObservers();
            registerReceivers();
            registerTaskListener();
            connectA2dpProxy();
            syncLowLatencyAudioMode(getActiveA2dpDevice(), true);

            updateForeground();
        });
    }

    private void connectA2dpProxy() {
        if (mAdapter == null) {
            Log.w(TAG, "Bluetooth adapter unavailable");
            return;
        }
        mAdapter.getProfileProxy(mContext, new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                if (profile != BluetoothProfile.A2DP) return;
                mHandler.post(() -> {
                    mA2dp = (BluetoothA2dp) proxy;
                    Log.d(TAG, "A2DP proxy connected");
                    reconcileAll();
                });
            }

            @Override
            public void onServiceDisconnected(int profile) {
                if (profile != BluetoothProfile.A2DP) return;
                mHandler.post(() -> mA2dp = null);
            }
        }, BluetoothProfile.A2DP);
    }

    private void registerObservers() {
        Uri enabledUri = Settings.Secure.getUriFor(KEY_LOW_LATENCY_DEVICES);
        mResolver.registerContentObserver(enabledUri, false, new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                loadEnabledDevices();
                reconcileAll();
            }
        }, UserHandle.USER_ALL);

        Uri gameListUri = Settings.System.getUriFor(KEY_GAMESPACE_GAME_LIST);
        mResolver.registerContentObserver(gameListUri, false, new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                loadGameSpacePackages();
                updateForeground();
            }
        }, UserHandle.USER_ALL);
    }

    private void registerReceivers() {
        IntentFilter btFilter = new IntentFilter();
        btFilter.addAction(BluetoothA2dp.ACTION_ACTIVE_DEVICE_CHANGED);
        btFilter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        btFilter.addAction(BluetoothA2dp.ACTION_CODEC_CONFIG_CHANGED);
        btFilter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        btFilter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                onBluetoothEvent(intent);
            }
        }, btFilter, null, mHandler, Context.RECEIVER_EXPORTED);

        IntentFilter screenFilter = new IntentFilter();
        screenFilter.addAction(Intent.ACTION_SCREEN_ON);
        screenFilter.addAction(Intent.ACTION_SCREEN_OFF);
        screenFilter.addAction(Intent.ACTION_USER_SWITCHED);
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    mScreenOn = true;
                    updateForeground();
                } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    mScreenOn = false;
                    scheduleExit(SCREEN_OFF_DEBOUNCE_MS);
                } else if (Intent.ACTION_USER_SWITCHED.equals(action)) {
                    loadEnabledDevices();
                    loadGameSpacePackages();
                    reconcileAll();
                }
            }
        }, screenFilter, null, mHandler, Context.RECEIVER_NOT_EXPORTED);

        IntentFilter pkgFilter = new IntentFilter();
        pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        pkgFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        pkgFilter.addDataScheme("package");
        mContext.registerReceiver(new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                Uri data = intent.getData();
                if (data != null && data.getSchemeSpecificPart() != null) {
                    mCategoryGameCache.remove(data.getSchemeSpecificPart());
                }
            }
        }, pkgFilter, null, mHandler, Context.RECEIVER_NOT_EXPORTED);
    }

    private void registerTaskListener() {
        try {
            ActivityTaskManager.getService().registerTaskStackListener(new TaskStackListener() {
                @Override
                public void onTaskStackChanged() {
                    scheduleForegroundUpdate();
                }

                @Override
                public void onTaskMovedToFront(
                        android.app.ActivityManager.RunningTaskInfo taskInfo) {
                    scheduleForegroundUpdate();
                }
            });
        } catch (Throwable t) {
            Log.e(TAG, "failed to register task stack listener", t);
        }
    }

    private void scheduleForegroundUpdate() {
        synchronized (mFgLock) {
            if (mFgPending) return;
            mFgPending = true;
        }
        mHandler.post(mUpdateForeground);
    }

    private void updateForeground() {
        synchronized (mFgLock) {
            mFgPending = false;
        }
        String pkg = getTopPackageName();
        boolean isGame = mScreenOn && pkg != null && isGamePackage(pkg);
        if (isGame != mForegroundGame) {
            Log.d(TAG, "foreground pkg=" + pkg + " isGame=" + isGame);
            mForegroundGame = isGame;
        }
        if (isGame) {
            mHandler.removeCallbacks(mExitLowLatency);
            if (!mLowLatencyActive) {
                mLowLatencyActive = true;
            }
            applyForActiveDevice();
        } else if (mLowLatencyActive) {
            scheduleExit(EXIT_DEBOUNCE_MS);
        } else {
            restoreAllIfNeeded();
        }
    }

    private void scheduleExit(long delayMs) {
        mHandler.removeCallbacks(mExitLowLatency);
        mHandler.postDelayed(mExitLowLatency, delayMs);
    }

    private void exitLowLatency() {
        if (mForegroundGame && mScreenOn) return;
        mLowLatencyActive = false;
        mHandler.removeCallbacks(mRetryApply);
        mRetryCounts.clear();
        restoreAllIfNeeded();
    }

    private String getTopPackageName() {
        try {
            ActivityTaskManager.RootTaskInfo info =
                    ActivityTaskManager.getService().getFocusedRootTaskInfo();
            if (info == null) return null;
            ComponentName top = info.topActivity;
            return top != null ? top.getPackageName() : null;
        } catch (Throwable t) {
            Log.w(TAG, "getFocusedRootTaskInfo failed", t);
            return null;
        }
    }

    private boolean isGamePackage(String pkg) {
        if (mGameSpacePkgs.contains(pkg)) return true;
        Boolean cached = mCategoryGameCache.get(pkg);
        if (cached != null) return cached;
        boolean game = false;
        try {
            ApplicationInfo ai = mPm.getApplicationInfo(pkg, 0);
            game = ai.category == ApplicationInfo.CATEGORY_GAME
                    || (ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
            mCategoryGameCache.put(pkg, game);
        } catch (PackageManager.NameNotFoundException ignored) {
            // Do not cache transient/uninstalled packages.
        }
        return game;
    }

    private void onBluetoothEvent(Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_ON) {
                connectA2dpProxy();
                syncLowLatencyAudioMode(getActiveA2dpDevice(), true);
            } else if (state == BluetoothAdapter.STATE_OFF) {
                mLowLatencyAllowedDevice = null;
                mLowLatencyAllowedMac = null;
                mRetryCounts.clear();
                mHandler.removeCallbacks(mRetryApply);
            }
            return;
        }
        BluetoothDevice device =
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action) && device != null) {
            int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE,
                    BluetoothDevice.BOND_NONE);
            if (bond == BluetoothDevice.BOND_NONE) {
                String mac = normMac(device.getAddress());
                if (mac.equals(mLowLatencyAllowedMac)) {
                    callSetLowLatencyAudioAllowed(device, false);
                    mLowLatencyAllowedDevice = null;
                    mLowLatencyAllowedMac = null;
                }
                removeSavedCodec(mac);
                removeEnabledMacFromSettings(mac);
            }
            return;
        }
        if (BluetoothA2dp.ACTION_ACTIVE_DEVICE_CHANGED.equals(action)) {
            syncLowLatencyAudioMode(device, true);
            if (mLowLatencyActive) {
                // Restore any previously switched device that is no longer active, then switch new.
                String activeMac = device != null ? normMac(device.getAddress()) : null;
                restoreExcept(activeMac);
                applyForActiveDevice();
            } else {
                restoreAllIfNeeded();
            }
        } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action) && device != null) {
            int state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE,
                    BluetoothProfile.STATE_DISCONNECTED);
            if (state == BluetoothProfile.STATE_CONNECTED) {
                reconcileAll();
            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                String mac = normMac(device.getAddress());
                if (mac.equals(mLowLatencyAllowedMac)) {
                    syncLowLatencyAudioMode(getActiveA2dpDevice(), true);
                }
            }
        } else if (BluetoothA2dp.ACTION_CODEC_CONFIG_CHANGED.equals(action) && device != null) {
            String mac = normMac(device.getAddress());
            if (!mLowLatencyActive && mSavedCodecs.containsKey(mac)) {
                restoreDevice(device);
            }
        }
    }

    private void reconcileAll() {
        syncLowLatencyAudioMode(getActiveA2dpDevice(), true);
        if (mLowLatencyActive) {
            String activeMac = getActiveMac();
            restoreExcept(activeMac);
            applyForActiveDevice();
        } else {
            restoreAllIfNeeded();
        }
    }

    private void syncLowLatencyAudioMode(BluetoothDevice activeDevice, boolean force) {
        if (mAdapter == null || !mAdapter.isEnabled()) {
            mLowLatencyAllowedDevice = null;
            mLowLatencyAllowedMac = null;
            return;
        }
        String activeMac = activeDevice != null ? normMac(activeDevice.getAddress()) : null;
        boolean wantAllow = activeMac != null && mEnabledMacs.contains(activeMac);

        if (mLowLatencyAllowedMac != null
                && (!wantAllow || !mLowLatencyAllowedMac.equals(activeMac))) {
            if (mLowLatencyAllowedDevice != null) {
                callSetLowLatencyAudioAllowed(mLowLatencyAllowedDevice, false);
            }
            mLowLatencyAllowedDevice = null;
            mLowLatencyAllowedMac = null;
        }

        if (wantAllow) {
            if (force || !activeMac.equals(mLowLatencyAllowedMac)) {
                if (callSetLowLatencyAudioAllowed(activeDevice, true)) {
                    mLowLatencyAllowedDevice = activeDevice;
                    mLowLatencyAllowedMac = activeMac;
                }
            }
        } else if (activeDevice != null && force) {
            callSetLowLatencyAudioAllowed(activeDevice, false);
        }
    }

    private boolean callSetLowLatencyAudioAllowed(BluetoothDevice device, boolean allowed) {
        String mac = normMac(device.getAddress());
        try {
            boolean ok = device.setLowLatencyAudioAllowed(allowed);
            Log.i(TAG, "setLowLatencyAudioAllowed(" + mac + ", " + allowed + ")=" + ok);
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "setLowLatencyAudioAllowed(" + mac + ", " + allowed + ") failed", t);
            return false;
        }
    }

    private BluetoothDevice getActiveA2dpDevice() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) return null;
        List<BluetoothDevice> active = adapter.getActiveDevices(BluetoothProfile.A2DP);
        return (active != null && !active.isEmpty()) ? active.get(0) : null;
    }

    private String getActiveMac() {
        if (mA2dp == null) return null;
        BluetoothDevice dev = getActiveA2dpDevice();
        return dev != null ? normMac(dev.getAddress()) : null;
    }

    private void applyForActiveDevice() {
        if (!mLowLatencyActive || mA2dp == null) return;
        BluetoothDevice device = getActiveA2dpDevice();
        if (device == null) return;
        String mac = normMac(device.getAddress());
        if (!mEnabledMacs.contains(mac)) {
            // If toggle was turned off while active in a game, restore immediately.
            restoreDevice(device);
            return;
        }
        BluetoothCodecStatus status;
        try {
            status = mA2dp.getCodecStatus(device);
        } catch (Throwable t) {
            Log.w(TAG, "getCodecStatus failed for " + mac, t);
            return;
        }
        if (status == null || status.getCodecConfig() == null) {
            int retries = mRetryCounts.getOrDefault(mac, 0);
            if (retries < MAX_CODEC_RETRIES) {
                mRetryCounts.put(mac, retries + 1);
                mHandler.removeCallbacks(mRetryApply);
                mHandler.postDelayed(mRetryApply, CODEC_RETRY_MS);
            }
            return;
        }
        mRetryCounts.remove(mac);

        BluetoothCodecConfig current = status.getCodecConfig();
        if (current.isMandatoryCodec()) {
            // Already on SBC; never overwrite an existing saved non-SBC codec.
            return;
        }

        BluetoothCodecConfig sbcConfig = buildSbcConfig(status);
        if (sbcConfig == null) {
            Log.w(TAG, "no selectable SBC config for " + mac);
            return;
        }

        if (!mSavedCodecs.containsKey(mac)) {
            saveCodec(mac, SavedCodec.from(current));
        }
        try {
            Log.i(TAG, "game active: switching " + mac + " from "
                    + codecName(current) + " to SBC low-latency");
            mA2dp.setCodecConfigPreference(device, sbcConfig);
        } catch (Throwable t) {
            Log.e(TAG, "setCodecConfigPreference(SBC) failed for " + mac, t);
            removeSavedCodec(mac);
        }
    }

    private void restoreAllIfNeeded() {
        restoreExcept(null);
    }

    private void restoreExcept(String keepMac) {
        if (mA2dp == null || mSavedCodecs.isEmpty()) return;
        List<BluetoothDevice> connected;
        try {
            connected = mA2dp.getConnectedDevices();
        } catch (Throwable t) {
            Log.w(TAG, "getConnectedDevices failed", t);
            return;
        }
        for (BluetoothDevice device : connected) {
            String mac = normMac(device.getAddress());
            if (keepMac != null && keepMac.equals(mac)) continue;
            if (mSavedCodecs.containsKey(mac)) {
                restoreDevice(device);
            }
        }
    }

    private void restoreDevice(BluetoothDevice device) {
        String mac = normMac(device.getAddress());
        SavedCodec saved = mSavedCodecs.get(mac);
        if (saved == null || mA2dp == null) return;

        BluetoothCodecStatus status;
        try {
            status = mA2dp.getCodecStatus(device);
        } catch (Throwable t) {
            Log.w(TAG, "getCodecStatus failed restoring " + mac, t);
            return;
        }
        if (status == null || status.getCodecConfig() == null) {
            return; // Keep saved record for retry on next codec/connection event.
        }
        BluetoothCodecConfig current = status.getCodecConfig();
        if (!current.isMandatoryCodec()) {
            // Already back on a non-SBC codec (either naturally or user changed manually).
            removeSavedCodec(mac);
            return;
        }

        BluetoothCodecConfig restored = buildRestoredConfig(status, saved);
        if (restored != null) {
            try {
                Log.i(TAG, "game exited: restoring " + mac + " to " + codecName(restored));
                mA2dp.setCodecConfigPreference(device, restored);
                removeSavedCodec(mac);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "setCodecConfigPreference(restore) failed for " + mac, t);
            }
        }
        try {
            Log.i(TAG, "fallback: enableOptionalCodecs for " + mac);
            mA2dp.enableOptionalCodecs(device);
            removeSavedCodec(mac);
        } catch (Throwable t) {
            Log.e(TAG, "enableOptionalCodecs fallback failed for " + mac, t);
        }
    }

    private static BluetoothCodecConfig buildSbcConfig(BluetoothCodecStatus status) {
        BluetoothCodecConfig sbcCap = null;
        for (BluetoothCodecConfig cap : status.getCodecsSelectableCapabilities()) {
            if (cap.isMandatoryCodec()) {
                sbcCap = cap;
                break;
            }
        }
        if (sbcCap == null) return null;

        int sr = pickPreferredBit(sbcCap.getSampleRate(),
                BluetoothCodecConfig.SAMPLE_RATE_48000,
                BluetoothCodecConfig.SAMPLE_RATE_44100);
        int bps = pickPreferredBit(sbcCap.getBitsPerSample(),
                BluetoothCodecConfig.BITS_PER_SAMPLE_16);
        int ch = pickPreferredBit(sbcCap.getChannelMode(),
                BluetoothCodecConfig.CHANNEL_MODE_STEREO);

        BluetoothCodecConfig.Builder b = new BluetoothCodecConfig.Builder();
        BluetoothCodecType extType = sbcCap.getExtendedCodecType();
        if (extType != null) {
            b.setExtendedCodecType(extType);
        } else {
            b.setCodecType(BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC);
        }
        BluetoothCodecConfig cfg = b
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(sr)
                .setBitsPerSample(bps)
                .setChannelMode(ch)
                .build();
        if (status.isCodecConfigSelectable(cfg)) return cfg;

        // Fallback to NONE selectors so native picks valid SBC parameters.
        BluetoothCodecConfig fallback = new BluetoothCodecConfig.Builder()
                .setCodecType(BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC)
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(BluetoothCodecConfig.SAMPLE_RATE_NONE)
                .setBitsPerSample(BluetoothCodecConfig.BITS_PER_SAMPLE_NONE)
                .setChannelMode(BluetoothCodecConfig.CHANNEL_MODE_NONE)
                .build();
        return status.isCodecConfigSelectable(fallback) ? fallback : null;
    }

    private static BluetoothCodecConfig buildRestoredConfig(
            BluetoothCodecStatus status, SavedCodec saved) {
        BluetoothCodecConfig cap = findMatchingCapability(status, saved);
        if (cap == null) return null;

        BluetoothCodecConfig.Builder b = new BluetoothCodecConfig.Builder();
        BluetoothCodecType extType = cap.getExtendedCodecType();
        if (extType != null) {
            b.setExtendedCodecType(extType);
        } else {
            b.setCodecType(cap.getCodecType());
        }
        BluetoothCodecConfig exact = b
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(saved.sampleRate)
                .setBitsPerSample(saved.bitsPerSample)
                .setChannelMode(saved.channelMode)
                .setCodecSpecific1(saved.cs1)
                .setCodecSpecific2(saved.cs2)
                .setCodecSpecific3(saved.cs3)
                .setCodecSpecific4(saved.cs4)
                .build();
        if (status.isCodecConfigSelectable(exact)) return exact;

        BluetoothCodecConfig.Builder b2 = new BluetoothCodecConfig.Builder();
        if (extType != null) {
            b2.setExtendedCodecType(extType);
        } else {
            b2.setCodecType(cap.getCodecType());
        }
        BluetoothCodecConfig relaxed = b2
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(BluetoothCodecConfig.SAMPLE_RATE_NONE)
                .setBitsPerSample(BluetoothCodecConfig.BITS_PER_SAMPLE_NONE)
                .setChannelMode(BluetoothCodecConfig.CHANNEL_MODE_NONE)
                .build();
        return status.isCodecConfigSelectable(relaxed) ? relaxed : null;
    }

    private static BluetoothCodecConfig findMatchingCapability(
            BluetoothCodecStatus status, SavedCodec saved) {
        for (BluetoothCodecConfig cap : status.getCodecsSelectableCapabilities()) {
            BluetoothCodecType ext = cap.getExtendedCodecType();
            if (saved.codecId >= 0 && ext != null && ext.getCodecId() == saved.codecId) {
                return cap;
            }
        }
        for (BluetoothCodecConfig cap : status.getCodecsSelectableCapabilities()) {
            if (!cap.isMandatoryCodec() && cap.getCodecType() == saved.codecType) {
                return cap;
            }
        }
        return null;
    }

    private static int pickPreferredBit(int mask, int... preferred) {
        for (int p : preferred) {
            if ((mask & p) != 0) return p;
        }
        return mask != 0 ? Integer.lowestOneBit(mask) : 0;
    }

    private void loadEnabledDevices() {
        mEnabledMacs.clear();
        String raw = Settings.Secure.getStringForUser(
                mResolver, KEY_LOW_LATENCY_DEVICES, UserHandle.USER_CURRENT);
        if (TextUtils.isEmpty(raw)) return;
        for (String entry : raw.split(",")) {
            String mac = normMac(entry.trim());
            if (!mac.isEmpty()) mEnabledMacs.add(mac);
        }
    }

    private void removeEnabledMacFromSettings(String mac) {
        if (!mEnabledMacs.remove(mac)) return;
        String value = String.join(",", mEnabledMacs);
        Settings.Secure.putStringForUser(
                mResolver, KEY_LOW_LATENCY_DEVICES, value, UserHandle.USER_CURRENT);
    }

    private void loadGameSpacePackages() {
        mGameSpacePkgs.clear();
        String raw = Settings.System.getStringForUser(
                mResolver, KEY_GAMESPACE_GAME_LIST, UserHandle.USER_CURRENT);
        if (TextUtils.isEmpty(raw)) return;
        for (String entry : raw.split(";")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            int eq = trimmed.indexOf('=');
            String pkg = eq >= 0 ? trimmed.substring(0, eq) : trimmed;
            if (!pkg.isEmpty()) mGameSpacePkgs.add(pkg);
        }
    }

    private void loadSavedCodecs() {
        mSavedCodecs.clear();
        for (Map.Entry<String, ?> e : mPrefs.getAll().entrySet()) {
            if (!e.getKey().startsWith(PREF_PREFIX) || !(e.getValue() instanceof String)) {
                continue;
            }
            SavedCodec sc = SavedCodec.deserialize((String) e.getValue());
            if (sc != null) {
                mSavedCodecs.put(e.getKey().substring(PREF_PREFIX.length()), sc);
            }
        }
    }

    private void saveCodec(String mac, SavedCodec sc) {
        mSavedCodecs.put(mac, sc);
        mPrefs.edit().putString(PREF_PREFIX + mac, sc.serialize()).apply();
    }

    private void removeSavedCodec(String mac) {
        if (mSavedCodecs.remove(mac) != null) {
            mPrefs.edit().remove(PREF_PREFIX + mac).apply();
        }
    }

    private static String codecName(BluetoothCodecConfig cfg) {
        BluetoothCodecType ext = cfg.getExtendedCodecType();
        return ext != null ? ext.getCodecName() : ("codec-" + cfg.getCodecType());
    }

    private static String normMac(String mac) {
        return mac == null ? "" : mac.toUpperCase(Locale.ROOT);
    }

    private static final class SavedCodec {
        final long codecId;
        final int codecType;
        final int sampleRate;
        final int bitsPerSample;
        final int channelMode;
        final long cs1, cs2, cs3, cs4;

        SavedCodec(long codecId, int codecType, int sampleRate, int bitsPerSample,
                int channelMode, long cs1, long cs2, long cs3, long cs4) {
            this.codecId = codecId;
            this.codecType = codecType;
            this.sampleRate = sampleRate;
            this.bitsPerSample = bitsPerSample;
            this.channelMode = channelMode;
            this.cs1 = cs1;
            this.cs2 = cs2;
            this.cs3 = cs3;
            this.cs4 = cs4;
        }

        static SavedCodec from(BluetoothCodecConfig cfg) {
            BluetoothCodecType ext = cfg.getExtendedCodecType();
            long id = ext != null ? ext.getCodecId() : -1L;
            return new SavedCodec(id, cfg.getCodecType(), cfg.getSampleRate(),
                    cfg.getBitsPerSample(), cfg.getChannelMode(),
                    cfg.getCodecSpecific1(), cfg.getCodecSpecific2(),
                    cfg.getCodecSpecific3(), cfg.getCodecSpecific4());
        }

        String serialize() {
            return codecId + "," + codecType + "," + sampleRate + "," + bitsPerSample + ","
                    + channelMode + "," + cs1 + "," + cs2 + "," + cs3 + "," + cs4;
        }

        static SavedCodec deserialize(String s) {
            String[] p = s.split(",");
            if (p.length != 9) return null;
            try {
                return new SavedCodec(
                        Long.parseLong(p[0]), Integer.parseInt(p[1]),
                        Integer.parseInt(p[2]), Integer.parseInt(p[3]),
                        Integer.parseInt(p[4]), Long.parseLong(p[5]),
                        Long.parseLong(p[6]), Long.parseLong(p[7]),
                        Long.parseLong(p[8]));
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
