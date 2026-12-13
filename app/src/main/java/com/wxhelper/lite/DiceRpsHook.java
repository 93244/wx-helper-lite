package com.wxhelper.lite;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

final class DiceRpsHook {

    private static final String TAG = "WxHelperLite";
    private static final String CLS_IE_MOJI_INFO = "com.tencent.mm.api.IEmojiInfo";
    private static final String MD5_MORRA = "9bd1281af3a31710a45b84d736363691";
    private static final String MD5_DICE = "08f223fa83f1ca34e143d1e580252c7c";
    private static final long ONE_SHOT_TTL_MS = 8000L;

    static final int MODE_DIALOG = 0;
    static final int MODE_PRESET = 1;

    private static final String[] DICE_LABELS = new String[] {
            "🎲 1 点", "🎲 2 点", "🎲 3 点", "🎲 4 点", "🎲 5 点", "🎲 6 点"
    };
    private static final String[] RPS_LABELS = new String[] {
            "✌️ 剪刀", "✊ 石头", "🖐️ 布"
    };

    private final List<XposedInterface.HookHandle> activeHandles = new ArrayList<>();
    private final AtomicInteger interceptCount = new AtomicInteger(0);
    private final Object oneShotLock = new Object();
    private final ThreadLocal<Boolean> bypassPanelClick = new ThreadLocal<>();
    private final Random random = new Random();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean enabled = false;
    private volatile int mode = MODE_DIALOG;
    private volatile int presetDice = 5;
    private volatile int presetRps = 1;

    private volatile int oneShotDice = -1;
    private volatile int oneShotRps = -1;
    private volatile long oneShotExpireAt = 0L;

    private volatile Method randomMethod;
    private volatile Method panelClickMethod;
    private volatile Class<?> emojiInfoInterface;
    private volatile String hookStatus = "未初始化";
    private volatile String lastAction = "暂无";
    private volatile boolean installed;

    synchronized boolean install(
            XposedModule module, ClassLoader classLoader, String apkPath, DexResolver sharedResolver) {
        uninstall();
        if (module == null || classLoader == null) {
            hookStatus = "缺少参数";
            return false;
        }

        try {
            emojiInfoInterface = Class.forName(CLS_IE_MOJI_INFO, false, classLoader);
        } catch (Throwable ignored) {
            emojiInfoInterface = null;
        }

        DexResolver localResolver = null;
        DexResolver resolver = sharedResolver;
        try {
            if (resolver == null && apkPath != null && !apkPath.isEmpty()) {
                localResolver = new DexResolver(module, classLoader, apkPath);
                resolver = localResolver;
            }
            if (resolver != null) {
                randomMethod = resolver.findMethodByInvokeNames(
                        "com.tencent.mm.sdk.platformtools",
                        true,
                        int.class,
                        new Class<?>[] { int.class, int.class },
                        "currentTimeMillis",
                        "nextInt");
                panelClickMethod = resolver.findMethodByStringsAnd(
                        "MicroMsg.EmojiPanelClickListener",
                        "penn send capture emoji click emoji: %s status: %d.");
            }
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "DiceRpsHook resolve failed", t);
        } finally {
            if (localResolver != null) {
                localResolver.close();
            }
        }

        if (randomMethod == null) {
            hookStatus = "未定位随机方法";
            return false;
        }

        try {
            XposedInterface.HookHandle randomHandle = module.hook(randomMethod)
                    .setId("wx-helper-lite.dice-rps.random")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> handleRandomCall(chain));
            activeHandles.add(randomHandle);
        } catch (Throwable t) {
            hookStatus = "随机方法Hook失败";
            module.log(Log.WARN, TAG, "DiceRpsHook failed to hook randomMethod", t);
            return false;
        }

        boolean panelHooked = false;
        if (panelClickMethod != null) {
            try {
                final Method targetPanelMethod = panelClickMethod;
                XposedInterface.HookHandle panelHandle = module.hook(targetPanelMethod)
                        .setId("wx-helper-lite.dice-rps.panel-click")
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> handlePanelClick(module, targetPanelMethod, chain));
                activeHandles.add(panelHandle);
                panelHooked = true;
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "DiceRpsHook failed to hook panelClickMethod", t);
            }
        }

        installed = true;
        hookStatus = panelHooked ? "已就绪" : "已就绪(仅预设模式)";
        module.log(Log.INFO, TAG, "DiceRpsHook installed: " + hookStatus
                + ", random=" + randomMethod.getDeclaringClass().getName() + "." + randomMethod.getName()
                + ", panel=" + (panelClickMethod != null
                ? panelClickMethod.getDeclaringClass().getName() + "." + panelClickMethod.getName()
                : "null"));
        return true;
    }

    private Object handleRandomCall(XposedInterface.Chain chain) throws Throwable {
        Object res = chain.proceed();
        if (!enabled) {
            return res;
        }
        List<Object> args = chain.getArgs();
        if (args == null || args.size() < 2) {
            return res;
        }
        Object arg0 = args.get(0);
        Object arg1 = args.get(1);
        if (!(arg0 instanceof Integer) || !(arg1 instanceof Integer)) {
            return res;
        }
        int maxVal = (Integer) arg0;
        int minVal = (Integer) arg1;
        if (minVal != 0) {
            return res;
        }

        if (maxVal == 2) {
            int chosen = consumeRpsResult();
            if (chosen >= 0 && chosen <= 2) {
                interceptCount.incrementAndGet();
                lastAction = "猜拳→" + rpsName(chosen);
                return Integer.valueOf(chosen);
            }
        } else if (maxVal == 5) {
            int chosen = consumeDiceResult();
            if (chosen >= 0 && chosen <= 5) {
                interceptCount.incrementAndGet();
                lastAction = "骰子→" + (chosen + 1) + "点";
                return Integer.valueOf(chosen);
            }
        }
        return res;
    }

    private int consumeRpsResult() {
        long now = SystemClock.elapsedRealtime();
        synchronized (oneShotLock) {
            if (oneShotRps >= 0 && now <= oneShotExpireAt) {
                int val = oneShotRps;
                oneShotRps = -1;
                return val;
            }
            if (now > oneShotExpireAt) {
                oneShotRps = -1;
                oneShotDice = -1;
            }
        }
        if (mode == MODE_PRESET || panelClickMethod == null) {
            return presetRps;
        }
        return -1;
    }

    private int consumeDiceResult() {
        long now = SystemClock.elapsedRealtime();
        synchronized (oneShotLock) {
            if (oneShotDice >= 0 && now <= oneShotExpireAt) {
                int val = oneShotDice;
                oneShotDice = -1;
                return val;
            }
            if (now > oneShotExpireAt) {
                oneShotRps = -1;
                oneShotDice = -1;
            }
        }
        if (mode == MODE_PRESET || panelClickMethod == null) {
            return presetDice;
        }
        return -1;
    }

    private Object handlePanelClick(
            XposedModule module, Method targetMethod, XposedInterface.Chain chain) throws Throwable {
        if (!enabled || mode != MODE_DIALOG || Boolean.TRUE.equals(bypassPanelClick.get())) {
            return chain.proceed();
        }
        List<Object> args = chain.getArgs();
        if (args == null || args.size() <= 3 || args.get(3) == null) {
            return chain.proceed();
        }
        Object clickPayload = args.get(3);
        Integer infoType = findFirstFinalIntField(clickPayload);
        if (infoType != null && infoType != 0) {
            return chain.proceed();
        }
        String md5 = extractEmojiMd5(clickPayload);
        final boolean isMorra = MD5_MORRA.equalsIgnoreCase(md5);
        final boolean isDice = MD5_DICE.equalsIgnoreCase(md5);
        if (!isMorra && !isDice) {
            return chain.proceed();
        }

        Activity activity = resolveActivity(chain.getThisObject(), args);
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return chain.proceed();
        }

        final Object thisObj = chain.getThisObject();
        final Object[] argsCopy = args.toArray(new Object[args.size()]);
        runOnUiThread(activity, () -> {
            if (isMorra) {
                showMorraPickerDialog(module, activity, targetMethod, thisObj, argsCopy);
            } else {
                showDicePickerDialog(module, activity, targetMethod, thisObj, argsCopy);
            }
        });
        return defaultReturnValue(targetMethod.getReturnType());
    }

    private void showMorraPickerDialog(
            XposedModule module,
            Activity activity,
            Method targetMethod,
            Object thisObj,
            Object[] argsCopy) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        try {
            new AlertDialog.Builder(activity)
                    .setTitle("选择猜拳手势")
                    .setItems(RPS_LABELS, (dialog, which) ->
                            dispatchSendRps(module, targetMethod, thisObj, argsCopy, which))
                    .setNeutralButton("随机", (dialog, which) ->
                            dispatchSendRps(module, targetMethod, thisObj, argsCopy, random.nextInt(3)))
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "showMorraPickerDialog failed", t);
            dispatchSendRps(module, targetMethod, thisObj, argsCopy, -1);
        }
    }

    private void showDicePickerDialog(
            XposedModule module,
            Activity activity,
            Method targetMethod,
            Object thisObj,
            Object[] argsCopy) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        try {
            new AlertDialog.Builder(activity)
                    .setTitle("选择骰子点数")
                    .setItems(DICE_LABELS, (dialog, which) ->
                            dispatchSendDice(module, targetMethod, thisObj, argsCopy, which))
                    .setNeutralButton("随机", (dialog, which) ->
                            dispatchSendDice(module, targetMethod, thisObj, argsCopy, random.nextInt(6)))
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "showDicePickerDialog failed", t);
            dispatchSendDice(module, targetMethod, thisObj, argsCopy, -1);
        }
    }

    private void dispatchSendRps(
            XposedModule module,
            Method targetMethod,
            Object thisObj,
            Object[] argsCopy,
            int value) {
        synchronized (oneShotLock) {
            oneShotRps = (value >= 0 && value <= 2) ? value : -1;
            oneShotDice = -1;
            oneShotExpireAt = oneShotRps >= 0 ? SystemClock.elapsedRealtime() + ONE_SHOT_TTL_MS : 0L;
        }
        replayPanelClick(module, targetMethod, thisObj, argsCopy);
    }

    private void dispatchSendDice(
            XposedModule module,
            Method targetMethod,
            Object thisObj,
            Object[] argsCopy,
            int value) {
        synchronized (oneShotLock) {
            oneShotDice = (value >= 0 && value <= 5) ? value : -1;
            oneShotRps = -1;
            oneShotExpireAt = oneShotDice >= 0 ? SystemClock.elapsedRealtime() + ONE_SHOT_TTL_MS : 0L;
        }
        replayPanelClick(module, targetMethod, thisObj, argsCopy);
    }

    private void replayPanelClick(
            XposedModule module, Method targetMethod, Object thisObj, Object[] argsCopy) {
        bypassPanelClick.set(Boolean.TRUE);
        try {
            targetMethod.invoke(thisObj, argsCopy);
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "replayPanelClick failed", t);
        } finally {
            bypassPanelClick.remove();
        }
    }

    private String extractEmojiMd5(Object payload) {
        if (payload == null) {
            return null;
        }
        for (Class<?> cls = payload.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(payload);
                    if (val == null) {
                        continue;
                    }
                    boolean isEmojiType = (emojiInfoInterface != null && emojiInfoInterface.isInstance(val))
                            || CLS_IE_MOJI_INFO.equals(f.getType().getName());
                    if (!isEmojiType) {
                        continue;
                    }
                    Method getMd5 = findZeroArgMethod(val.getClass(), "getMd5");
                    if (getMd5 != null) {
                        Object md5Obj = getMd5.invoke(val);
                        if (md5Obj instanceof String) {
                            return (String) md5Obj;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static Method findZeroArgMethod(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        try {
            Method m = cls.getMethod(name);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Integer findFirstFinalIntField(Object obj) {
        if (obj == null) {
            return null;
        }
        for (Class<?> cls = obj.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())
                        && Modifier.isFinal(f.getModifiers())
                        && f.getType() == int.class) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(obj);
                        if (v instanceof Integer) {
                            return (Integer) v;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static Activity resolveActivity(Object thisObj, List<Object> args) {
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof View) {
                    Activity a = SnsLongScreenshotHook.unwrapActivity(((View) arg).getContext());
                    if (isValidActivity(a)) {
                        return a;
                    }
                } else if (arg instanceof Context) {
                    Activity a = SnsLongScreenshotHook.unwrapActivity((Context) arg);
                    if (isValidActivity(a)) {
                        return a;
                    }
                }
            }
        }
        Activity fromThis = SnsLongScreenshotHook.findActivityFromObject(thisObj);
        if (isValidActivity(fromThis)) {
            return fromThis;
        }
        return findTopResumedActivity();
    }

    private static Activity findTopResumedActivity() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method currentAt = atClass.getDeclaredMethod("currentActivityThread");
            currentAt.setAccessible(true);
            Object at = currentAt.invoke(null);
            if (at == null) {
                return null;
            }
            Field mActivitiesField = atClass.getDeclaredField("mActivities");
            mActivitiesField.setAccessible(true);
            Object raw = mActivitiesField.get(at);
            if (!(raw instanceof Map)) {
                return null;
            }
            Map<?, ?> activities = (Map<?, ?>) raw;
            Activity fallback = null;
            for (Object record : activities.values()) {
                if (record == null) {
                    continue;
                }
                Class<?> recClass = record.getClass();
                Field actField = recClass.getDeclaredField("activity");
                actField.setAccessible(true);
                Object actObj = actField.get(record);
                if (!(actObj instanceof Activity)) {
                    continue;
                }
                Activity act = (Activity) actObj;
                if (!isValidActivity(act)) {
                    continue;
                }
                Field pausedField = recClass.getDeclaredField("paused");
                pausedField.setAccessible(true);
                boolean paused = pausedField.getBoolean(record);
                if (!paused) {
                    return act;
                }
                fallback = act;
            }
            return fallback;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isValidActivity(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private void runOnUiThread(Activity activity, Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else if (activity != null) {
            activity.runOnUiThread(action);
        } else {
            mainHandler.post(action);
        }
    }

    private static Object defaultReturnValue(Class<?> returnType) {
        if (returnType == boolean.class) {
            return Boolean.FALSE;
        }
        if (returnType == int.class) {
            return 0;
        }
        if (returnType == long.class) {
            return 0L;
        }
        return null;
    }

    boolean isInstalled() {
        return installed;
    }

    boolean isEnabled() {
        return enabled;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    int getMode() {
        return mode;
    }

    void setMode(int mode) {
        this.mode = (mode == MODE_PRESET) ? MODE_PRESET : MODE_DIALOG;
    }

    int getPresetDice() {
        return presetDice;
    }

    void setPresetDice(int value) {
        if (value < 0) {
            this.presetDice = 0;
        } else if (value > 5) {
            this.presetDice = 5;
        } else {
            this.presetDice = value;
        }
    }

    int getPresetRps() {
        return presetRps;
    }

    void setPresetRps(int value) {
        if (value < 0) {
            this.presetRps = 0;
        } else if (value > 2) {
            this.presetRps = 2;
        } else {
            this.presetRps = value;
        }
    }

    static String rpsName(int value) {
        if (value == 0) {
            return "剪刀";
        }
        if (value == 2) {
            return "布";
        }
        return "石头";
    }

    String getCompactSummary() {
        if (!enabled) {
            return "已关闭";
        }
        if (mode == MODE_DIALOG && panelClickMethod != null) {
            return "弹窗现选";
        }
        return "预设: " + (presetDice + 1) + "点/" + rpsName(presetRps);
    }

    String getStatusSummary() {
        String modeDesc = (mode == MODE_DIALOG && panelClickMethod != null)
                ? "发送时弹窗现选"
                : ("固定预设(" + (presetDice + 1) + "点/" + rpsName(presetRps) + ")");
        return "骰子猜拳自定义：" + hookStatus
                + "（开关：" + (enabled ? "开启" : "关闭")
                + " / 模式：" + modeDesc
                + " / 生效 " + interceptCount.get() + " 次"
                + " / 最近：" + lastAction + "）";
    }

    String getSanitizedStatusSummary() {
        return "骰子猜拳自定义：" + hookStatus
                + "（开关：" + (enabled ? "开启" : "关闭")
                + " / 生效 " + interceptCount.get() + " 次）";
    }

    synchronized void uninstall() {
        installed = false;
        for (XposedInterface.HookHandle handle : activeHandles) {
            try {
                handle.unhook();
            } catch (Throwable ignored) {
            }
        }
        activeHandles.clear();
        synchronized (oneShotLock) {
            oneShotDice = -1;
            oneShotRps = -1;
            oneShotExpireAt = 0L;
        }
        randomMethod = null;
        panelClickMethod = null;
        emojiInfoInterface = null;
        hookStatus = "未初始化";
    }
}
