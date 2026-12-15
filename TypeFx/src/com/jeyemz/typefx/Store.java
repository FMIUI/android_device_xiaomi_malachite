/*
 * Copyright (c) 2026 Jeyemz (TypeFx, MIT License)
 * Adapted for PenguinOS: values go to Settings.Global instead of LSPosed's remote preferences.
 */
package com.jeyemz.typefx;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;

import java.util.Map;

/**
 * Settings storage. A local copy keeps the screen working; every change is also written to
 * Settings.Global typefx_config as "key=value;...", which the framework's TypeFx reads in every
 * app (com.android.internal.widget.typefx.Config).
 */
final class Store {
    private Store() {}

    static final String PREFS = "typefx_prefs";
    private static final String SETTING = "typefx_config";

    private static SharedPreferences local;
    private static Context app;
    private static Runnable listener;

    static void init(Context c) {
        if (local == null) {
            app = c.getApplicationContext();
            local = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        }
        push();
    }

    /** Whether TypeFx is on (shown in the header chip). */
    static boolean connected() {
        return local != null && local.getBoolean("enabled", false);
    }

    /** Called when the on/off state changes (on the main thread). */
    static void setListener(Runnable r) { listener = r; }

    /** Writes every saved value to the framework; "enabled" defaults to off. */
    private static void push() {
        if (local == null || app == null) return;
        StringBuilder sb = new StringBuilder();
        Map<String, ?> all = local.getAll();
        if (!all.containsKey("enabled")) sb.append("enabled=false");
        for (Map.Entry<String, ?> en : all.entrySet()) {
            Object v = en.getValue();
            if (!(v instanceof Boolean) && !(v instanceof Integer) && !(v instanceof Float)) continue;
            if (sb.length() > 0) sb.append(';');
            sb.append(en.getKey()).append('=').append(v);
        }
        try {
            Settings.Global.putString(app.getContentResolver(), SETTING, sb.toString());
        } catch (Throwable ignored) { }
    }

    static boolean getBoolean(String k, boolean d) { return local.getBoolean(k, d); }
    static int getInt(String k, int d) { return local.getInt(k, d); }
    static float getFloat(String k, float d) { return local.getFloat(k, d); }

    static void putBoolean(String k, boolean v) {
        local.edit().putBoolean(k, v).commit();
        push();
        if ("enabled".equals(k) && listener != null) listener.run();
    }

    static void putInt(String k, int v) {
        local.edit().putInt(k, v).commit();
        push();
    }

    static void putFloat(String k, float v) {
        local.edit().putFloat(k, v).commit();
        push();
    }

    static void clear() {
        local.edit().clear().commit();
        push();
        if (listener != null) listener.run();
    }
}
