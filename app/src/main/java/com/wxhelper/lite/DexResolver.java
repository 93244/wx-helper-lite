package com.wxhelper.lite;

import android.util.Log;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindField;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.FieldMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.FieldDataList;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.MethodDataList;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;

import io.github.libxposed.api.XposedModule;

final class DexResolver implements AutoCloseable {

    private static final String TAG = "WxHelperLite";
    private static volatile boolean libraryLoaded = false;

    private final XposedModule module;
    private final ClassLoader classLoader;
    private final String apkPath;
    private DexKitBridge bridge;
    private boolean bridgeInitialized;
    private String bridgeMode = "版本缓存";
    private String lastError = "";

    DexResolver(XposedModule module, ClassLoader classLoader, String apkPath) {
        this.module = module;
        this.classLoader = classLoader;
        this.apkPath = apkPath;
    }

    private synchronized DexKitBridge ensureBridge() {
        if (bridgeInitialized) {
            return bridge;
        }
        bridgeInitialized = true;
        ensureLibraryLoaded(module);
        bridge = createBridge(apkPath, classLoader);
        return bridge;
    }

    private synchronized void ensureLibraryLoaded(XposedModule module) {
        if (libraryLoaded) {
            return;
        }
        try {
            System.loadLibrary("dexkit");
            libraryLoaded = true;
        } catch (UnsatisfiedLinkError e) {
            lastError = "loadLibrary(dexkit): " + e.getMessage();
            module.log(Log.WARN, TAG, "System.loadLibrary(\"dexkit\") failed", e);
        }
    }

    private DexKitBridge createBridge(String apkPath, ClassLoader cl) {
        if (cl != null) {
            try {
                DexKitBridge b = DexKitBridge.create(cl, true);
                bridgeMode = "ClassLoader(" + cl.getClass().getSimpleName() + ")";
                module.log(Log.INFO, TAG, "DexKitBridge ready via ClassLoader: " + cl);
                return b;
            } catch (Throwable t) {
                lastError = "ClassLoader桥接失败: " + t.getClass().getSimpleName() + ": " + t.getMessage();
                module.log(Log.WARN, TAG, "DexKitBridge.create(ClassLoader, true) failed, fallback to apkPath", t);
            }
        }
        if (apkPath != null && !apkPath.isEmpty()) {
            try {
                DexKitBridge b = DexKitBridge.create(apkPath);
                bridgeMode = "ApkPath";
                module.log(Log.INFO, TAG, "DexKitBridge ready via apkPath: " + apkPath);
                return b;
            } catch (Throwable t) {
                lastError = "ApkPath桥接失败: " + t.getClass().getSimpleName() + ": " + t.getMessage();
                module.log(Log.ERROR, TAG, "DexKitBridge.create(apkPath) failed", t);
            }
        }
        bridgeMode = "创建失败";
        return null;
    }

    String getBridgeMode() {
        if (!bridgeInitialized) {
            return "版本缓存(" + DexCacheStore.getDiagSummary() + ")";
        }
        return bridgeMode + " | 缓存(" + DexCacheStore.getDiagSummary() + ")";
    }

    String getLastError() {
        return lastError;
    }

    Method findMethodByString(String anchor) {
        if (anchor == null || anchor.isEmpty()) {
            return null;
        }
        String cacheKey = "m_str:" + anchor;
        DexCacheStore.MethodEntry cached = DexCacheStore.lookupMethod(cacheKey, classLoader);
        if (cached.cached) {
            return cached.method;
        }
        DexCacheStore.recordMiss();
        DexKitBridge b = ensureBridge();
        if (b == null) {
            return null;
        }
        try {
            MethodMatcher matcher = MethodMatcher.create().addEqString(anchor);
            FindMethod query = FindMethod.create().matcher(matcher);
            MethodDataList results = b.findMethod(query);
            for (MethodData data : results) {
                if (!data.isMethod()) {
                    continue;
                }
                Method method = data.getMethodInstance(classLoader);
                method.setAccessible(true);
                DexCacheStore.putMethod(cacheKey, method);
                return method;
            }
            DexCacheStore.putMethodMiss(cacheKey);
        } catch (Throwable t) {
            lastError = "findMethodByString: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            module.log(Log.ERROR, TAG, "findMethodByString failed for anchor: " + anchor, t);
        }
        return null;
    }

    Method findMethodByStringsAnd(String... anchors) {
        if (anchors == null || anchors.length == 0) {
            return null;
        }
        boolean hasAnyAnchor = false;
        for (String anchor : anchors) {
            if (anchor != null && !anchor.isEmpty()) {
                hasAnyAnchor = true;
                break;
            }
        }
        if (!hasAnyAnchor) {
            return null;
        }
        String cacheKey = "m_and:" + joinAnchors(anchors);
        DexCacheStore.MethodEntry cached = DexCacheStore.lookupMethod(cacheKey, classLoader);
        if (cached.cached) {
            return cached.method;
        }
        DexCacheStore.recordMiss();
        DexKitBridge b = ensureBridge();
        if (b == null) {
            return null;
        }
        try {
            MethodMatcher matcher = MethodMatcher.create();
            for (String anchor : anchors) {
                if (anchor != null && !anchor.isEmpty()) {
                    matcher.addEqString(anchor);
                }
            }
            FindMethod query = FindMethod.create().matcher(matcher);
            MethodDataList results = b.findMethod(query);
            for (MethodData data : results) {
                if (!data.isMethod()) {
                    continue;
                }
                Method method = data.getMethodInstance(classLoader);
                method.setAccessible(true);
                DexCacheStore.putMethod(cacheKey, method);
                return method;
            }
            DexCacheStore.putMethodMiss(cacheKey);
        } catch (Throwable t) {
            lastError = "findMethodByStringsAnd: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            module.log(Log.ERROR, TAG, "findMethodByStringsAnd failed", t);
        }
        return null;
    }

    Method findMethodByShape(Class<?> declaringClass, String anchor, Class<?> returnType, Class<?>... paramTypes) {
        if (declaringClass == null) {
            return null;
        }
        String cacheKey = buildShapeCacheKey(declaringClass, anchor, returnType, paramTypes);
        DexCacheStore.MethodEntry cached = DexCacheStore.lookupMethod(cacheKey, classLoader);
        if (cached.cached) {
            return cached.method;
        }
        DexCacheStore.recordMiss();
        DexKitBridge b = ensureBridge();
        if (b == null) {
            return null;
        }
        try {
            MethodMatcher matcher = MethodMatcher.create()
                    .addEqString(anchor)
                    .declaredClass(declaringClass);
            if (returnType != null) {
                matcher.returnType(returnType);
            }
            if (paramTypes != null) {
                for (Class<?> paramType : paramTypes) {
                    matcher.addParamType(paramType);
                }
            }
            FindMethod query = FindMethod.create().matcher(matcher);
            MethodDataList results = b.findMethod(query);
            for (MethodData data : results) {
                if (!data.isMethod()) {
                    continue;
                }
                Method method = data.getMethodInstance(classLoader);
                if (returnType != null && !returnType.equals(method.getReturnType())) {
                    continue;
                }
                if (paramTypes != null && !Arrays.equals(method.getParameterTypes(), paramTypes)) {
                    continue;
                }
                method.setAccessible(true);
                DexCacheStore.putMethod(cacheKey, method);
                return method;
            }
            DexCacheStore.putMethodMiss(cacheKey);
        } catch (Throwable t) {
            lastError = "findMethodByShape: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            module.log(Log.ERROR, TAG, "findMethodByShape failed for anchor: " + anchor, t);
        }
        return null;
    }

    Method findSetterForColumn(Class<?> msgInfoClass, String fieldName, Class<?> paramType) {
        if (msgInfoClass == null) {
            return null;
        }
        String cacheKey = "setter:" + msgInfoClass.getName() + ":" + fieldName + ":"
                + (paramType != null ? paramType.getName() : "");
        DexCacheStore.MethodEntry cached = DexCacheStore.lookupMethod(cacheKey, classLoader);
        if (cached.cached) {
            return cached.method;
        }
        Class<?> ownerClass = findFieldOwner(msgInfoClass, fieldName);
        if (ownerClass == null) {
            module.log(Log.WARN, TAG, "Setter field owner not found: " + fieldName);
            DexCacheStore.putMethodMiss(cacheKey);
            return null;
        }
        DexCacheStore.recordMiss();
        DexKitBridge b = ensureBridge();
        if (b == null) {
            return null;
        }
        try {
            FindField query = FindField.create()
                    .matcher(FieldMatcher.create()
                            .declaredClass(ownerClass)
                            .name(fieldName));
            FieldDataList fields = b.findField(query);
            if (fields.isEmpty()) {
                module.log(Log.WARN, TAG, "FieldData not found for: " + ownerClass.getName() + "." + fieldName);
                DexCacheStore.putMethodMiss(cacheKey);
                return null;
            }
            MethodDataList writers = fields.get(0).getWriters();
            for (MethodData writer : writers) {
                if (!writer.isMethod()) {
                    continue;
                }
                Method method = writer.getMethodInstance(classLoader);
                if (method.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] params = method.getParameterTypes();
                if (params.length != 1) {
                    continue;
                }
                if (matchesParamType(params[0], paramType)) {
                    method.setAccessible(true);
                    DexCacheStore.putMethod(cacheKey, method);
                    return method;
                }
            }
            DexCacheStore.putMethodMiss(cacheKey);
        } catch (Throwable t) {
            lastError = "findSetterForColumn: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            module.log(Log.ERROR, TAG, "findSetterForColumn failed for field: " + fieldName, t);
        }
        return null;
    }

    private static Class<?> findFieldOwner(Class<?> startClass, String fieldName) {
        Class<?> current = startClass;
        while (current != null && current != Object.class) {
            try {
                Field f = current.getDeclaredField(fieldName);
                if (f != null) {
                    return current;
                }
            } catch (NoSuchFieldException ignored) {
            }
            current = current.getSuperclass();
        }
        return null;
    }

    private static boolean matchesParamType(Class<?> candidate, Class<?> expected) {
        if (candidate.equals(expected) || candidate.isAssignableFrom(expected)) {
            return true;
        }
        if (expected == int.class && candidate == Integer.class) return true;
        if (expected == long.class && candidate == Long.class) return true;
        if (expected == boolean.class && candidate == Boolean.class) return true;
        return false;
    }

    private static String joinAnchors(String... anchors) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < anchors.length; i++) {
            if (i > 0) {
                sb.append('\u0001');
            }
            if (anchors[i] != null) {
                sb.append(anchors[i]);
            }
        }
        return sb.toString();
    }

    private static String buildShapeCacheKey(
            Class<?> declaringClass, String anchor, Class<?> returnType, Class<?>... paramTypes) {
        StringBuilder sb = new StringBuilder();
        sb.append("shape:")
                .append(declaringClass.getName())
                .append('|')
                .append(anchor != null ? anchor : "")
                .append('|')
                .append(returnType != null ? returnType.getName() : "")
                .append('|');
        if (paramTypes != null) {
            for (int i = 0; i < paramTypes.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(paramTypes[i] != null ? paramTypes[i].getName() : "");
            }
        }
        return sb.toString();
    }

    @Override
    public synchronized void close() {
        if (bridge != null) {
            try {
                bridge.close();
            } catch (Throwable ignored) {
            }
            bridge = null;
        }
        bridgeInitialized = false;
    }
}
