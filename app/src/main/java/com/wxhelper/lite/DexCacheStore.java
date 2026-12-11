package com.wxhelper.lite;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

final class DexCacheStore {

    private static final String PREFS_MAIN = "wx_helper_lite_dex_cache_main";
    private static final String PREFS_PUSH = "wx_helper_lite_dex_cache_push";
    private static final String KEY_VERSION = "__cache_version_key__";
    private static final String SENTINEL_NONE = "__NONE__";
    private static final String SCHEMA_PREFIX = "v1:";

    static final class MethodEntry {
        static final MethodEntry MISS_CACHE = new MethodEntry(false, null);
        static final MethodEntry CACHED_NULL = new MethodEntry(true, null);

        final boolean cached;
        final Method method;

        MethodEntry(boolean cached, Method method) {
            this.cached = cached;
            this.method = method;
        }
    }

    private static volatile Context appContext;
    private static volatile String currentPrefsName = PREFS_MAIN;
    private static volatile String currentVersionKey = "";
    private static final AtomicInteger hitCount = new AtomicInteger(0);
    private static final AtomicInteger missCount = new AtomicInteger(0);

    private DexCacheStore() {
    }

    static synchronized void init(Context context, long weChatVersionCode, String apkPath) {
        init(context, "", weChatVersionCode, apkPath);
    }

    static synchronized void init(
            Context context, String processName, long weChatVersionCode, String apkPath) {
        Context app = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext()
                : context;
        if (app == null) {
            return;
        }
        String prefsName = resolvePrefsName(processName);
        String newKey = SCHEMA_PREFIX + buildVersionKey(weChatVersionCode, apkPath);
        if (appContext != null
                && prefsName.equals(currentPrefsName)
                && newKey.equals(currentVersionKey)) {
            appContext = app;
            return;
        }

        appContext = app;
        currentPrefsName = prefsName;
        currentVersionKey = newKey;
        hitCount.set(0);
        missCount.set(0);

        try {
            SharedPreferences sp = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
            String storedKey = sp.getString(KEY_VERSION, "");
            if (!newKey.equals(storedKey)) {
                sp.edit().clear().putString(KEY_VERSION, newKey).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    static synchronized void clear(Context context) {
        hitCount.set(0);
        missCount.set(0);
        Context app = context != null && context.getApplicationContext() != null
                ? context.getApplicationContext()
                : (context != null ? context : appContext);
        if (app == null) {
            return;
        }
        String ver = currentVersionKey;
        String activePrefs = currentPrefsName;
        String[] allPrefs = new String[] { PREFS_MAIN, PREFS_PUSH, activePrefs };
        for (String name : allPrefs) {
            if (TextUtils.isEmpty(name)) {
                continue;
            }
            try {
                SharedPreferences sp = app.getSharedPreferences(name, Context.MODE_PRIVATE);
                SharedPreferences.Editor editor = sp.edit().clear();
                if (name.equals(activePrefs) && !TextUtils.isEmpty(ver)) {
                    editor.putString(KEY_VERSION, ver);
                }
                editor.apply();
            } catch (Throwable ignored) {
            }
        }
    }

    static void recordMiss() {
        missCount.incrementAndGet();
    }

    static int getMissCount() {
        return missCount.get();
    }

    static String getDiagSummary() {
        if (appContext == null || TextUtils.isEmpty(currentVersionKey)) {
            return "未初始化";
        }
        return "命中 " + hitCount.get() + " / 扫描 " + missCount.get();
    }

    static MethodEntry lookupMethod(String rawKey, ClassLoader cl) {
        Context app = appContext;
        String prefsName = currentPrefsName;
        String versionKey = currentVersionKey;
        if (app == null || cl == null || TextUtils.isEmpty(rawKey) || TextUtils.isEmpty(versionKey)) {
            return MethodEntry.MISS_CACHE;
        }
        try {
            SharedPreferences sp = app.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
            if (!versionKey.equals(sp.getString(KEY_VERSION, ""))) {
                return MethodEntry.MISS_CACHE;
            }
            String serialized = sp.getString(hashKey(rawKey), null);
            if (TextUtils.isEmpty(serialized)) {
                return MethodEntry.MISS_CACHE;
            }
            if (SENTINEL_NONE.equals(serialized)) {
                hitCount.incrementAndGet();
                return MethodEntry.CACHED_NULL;
            }
            String[] parts = serialized.split("\\|", -1);
            if (parts.length < 4
                    || TextUtils.isEmpty(parts[0])
                    || TextUtils.isEmpty(parts[1])
                    || TextUtils.isEmpty(parts[2])) {
                return MethodEntry.MISS_CACHE;
            }
            Class<?> owner = Class.forName(parts[0], false, cl);
            Class<?> expectedReturnType = resolveType(cl, parts[2]);
            if (expectedReturnType == null) {
                return MethodEntry.MISS_CACHE;
            }
            Class<?>[] paramTypes;
            if (TextUtils.isEmpty(parts[3])) {
                paramTypes = new Class<?>[0];
            } else {
                String[] typeNames = parts[3].split(",", -1);
                paramTypes = new Class<?>[typeNames.length];
                for (int i = 0; i < typeNames.length; i++) {
                    Class<?> resolved = resolveType(cl, typeNames[i]);
                    if (resolved == null) {
                        return MethodEntry.MISS_CACHE;
                    }
                    paramTypes[i] = resolved;
                }
            }

            Method fallbackMatch = null;
            for (Method candidate : owner.getDeclaredMethods()) {
                if (!parts[1].equals(candidate.getName())) {
                    continue;
                }
                if (!expectedReturnType.equals(candidate.getReturnType())) {
                    continue;
                }
                if (!Arrays.equals(candidate.getParameterTypes(), paramTypes)) {
                    continue;
                }
                if (!candidate.isBridge() && !candidate.isSynthetic()) {
                    candidate.setAccessible(true);
                    hitCount.incrementAndGet();
                    return new MethodEntry(true, candidate);
                }
                if (fallbackMatch == null) {
                    fallbackMatch = candidate;
                }
            }
            if (fallbackMatch != null) {
                fallbackMatch.setAccessible(true);
                hitCount.incrementAndGet();
                return new MethodEntry(true, fallbackMatch);
            }
            return MethodEntry.MISS_CACHE;
        } catch (Throwable ignored) {
            return MethodEntry.MISS_CACHE;
        }
    }

    static void putMethod(String rawKey, Method method) {
        Context app = appContext;
        String prefsName = currentPrefsName;
        String versionKey = currentVersionKey;
        if (app == null || method == null || TextUtils.isEmpty(rawKey) || TextUtils.isEmpty(versionKey)) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            sb.append(method.getDeclaringClass().getName())
                    .append('|')
                    .append(method.getName())
                    .append('|')
                    .append(encodeType(method.getReturnType()))
                    .append('|');
            Class<?>[] params = method.getParameterTypes();
            for (int i = 0; i < params.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(encodeType(params[i]));
            }
            app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_VERSION, versionKey)
                    .putString(hashKey(rawKey), sb.toString())
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    static void putMethodMiss(String rawKey) {
        Context app = appContext;
        String prefsName = currentPrefsName;
        String versionKey = currentVersionKey;
        if (app == null || TextUtils.isEmpty(rawKey) || TextUtils.isEmpty(versionKey)) {
            return;
        }
        try {
            app.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_VERSION, versionKey)
                    .putString(hashKey(rawKey), SENTINEL_NONE)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    private static String resolvePrefsName(String processName) {
        if (TextUtils.isEmpty(processName) || "com.tencent.mm".equals(processName)) {
            return PREFS_MAIN;
        }
        if ("com.tencent.mm:push".equals(processName)) {
            return PREFS_PUSH;
        }
        return "wx_helper_lite_dex_cache_" + processName.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static String buildVersionKey(long weChatVersionCode, String apkPath) {
        long size = 0L;
        long lastMod = 0L;
        if (!TextUtils.isEmpty(apkPath)) {
            try {
                File f = new File(apkPath);
                if (f.exists()) {
                    size = f.length();
                    lastMod = f.lastModified();
                }
            } catch (Throwable ignored) {
            }
        }
        return weChatVersionCode + ":" + size + ":" + lastMod;
    }

    private static String encodeType(Class<?> type) {
        if (type == int.class) return "int";
        if (type == long.class) return "long";
        if (type == boolean.class) return "boolean";
        if (type == byte.class) return "byte";
        if (type == short.class) return "short";
        if (type == char.class) return "char";
        if (type == float.class) return "float";
        if (type == double.class) return "double";
        if (type == void.class) return "void";
        return type.getName();
    }

    private static Class<?> resolveType(ClassLoader cl, String name) {
        if ("int".equals(name)) return int.class;
        if ("long".equals(name)) return long.class;
        if ("boolean".equals(name)) return boolean.class;
        if ("byte".equals(name)) return byte.class;
        if ("short".equals(name)) return short.class;
        if ("char".equals(name)) return char.class;
        if ("float".equals(name)) return float.class;
        if ("double".equals(name)) return double.class;
        if ("void".equals(name)) return void.class;
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String hashKey(String rawKey) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(rawKey.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(2 + digest.length * 2);
            hex.append("k_");
            for (byte b : digest) {
                int v = b & 0xFF;
                if (v < 0x10) {
                    hex.append('0');
                }
                hex.append(Integer.toHexString(v));
            }
            return hex.toString();
        } catch (Throwable ignored) {
            return "k_" + Integer.toHexString(rawKey.hashCode()) + "_" + rawKey.length();
        }
    }
}
