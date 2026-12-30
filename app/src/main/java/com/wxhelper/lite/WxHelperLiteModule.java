package com.wxhelper.lite;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

public class WxHelperLiteModule extends XposedModule {

    private static final String TAG = "WxHelperLite";
    private static final String TARGET_PACKAGE = "com.tencent.mm";
    private static final String PUSH_PROCESS = "com.tencent.mm:push";
    private static final String PREFS_NAME = "wx_helper_lite_prefs";
    private static final String KEY_ENABLED = "anti_revoke_enabled";
    private static final String KEY_ANTI_REVOKE_TIP = "anti_revoke_tip_template";
    private static final String KEY_LONG_SHOT_ENABLED = "sns_long_shot_enabled";
    private static final String KEY_VIDEO_FORWARD_ENABLED = "sns_video_forward_enabled";
    private static final String KEY_MENU_PURIFY_ENABLED = "chat_menu_purify_enabled";
    private static final String KEY_HIDDEN_MENU_TITLES = "chat_menu_hidden_titles";
    private static final String KEY_VOICE_FORWARD_ENABLED = "voice_forward_enabled";
    private static final String KEY_DICE_RPS_ENABLED = "dice_rps_enabled";
    private static final String KEY_DICE_RPS_MODE = "dice_rps_mode";
    private static final String KEY_DICE_VALUE = "dice_value";
    private static final String KEY_RPS_VALUE = "rps_value";
    private static final String KEY_BOTTOM_TAB_PURIFY = "bottom_tab_purify_enabled";
    private static final String KEY_BOTTOM_TAB_HIDE_DISCOVER = "bottom_tab_hide_discover";
    private static final String KEY_BOTTOM_TAB_HIDE_CONTACTS = "bottom_tab_hide_contacts";
    private static final String KEY_BOTTOM_TAB_HIDE_ALL = "bottom_tab_hide_all";
    private static final String KEY_PLUS_MENU_ENTRY = "plus_menu_entry_enabled";
    private static final String ACTION_TOGGLE_CHANGED = "com.wxhelper.lite.ACTION_TOGGLE_CHANGED";

    private final AntiRevokeHook antiRevokeHook = new AntiRevokeHook();
    private final SnsLongScreenshotHook snsLongShotHook = new SnsLongScreenshotHook();
    private final ChatMenuPurifyHook chatMenuPurifyHook = new ChatMenuPurifyHook();
    private final VoiceForwardHook voiceForwardHook = new VoiceForwardHook(antiRevokeHook);
    private final DiceRpsHook diceRpsHook = new DiceRpsHook();
    private final BottomTabPurifyHook bottomTabPurifyHook = new BottomTabPurifyHook();
    private final SettingsMenuHook settingsMenuHook = new SettingsMenuHook();
    private final AtomicBoolean installed = new AtomicBoolean(false);
    private final AtomicBoolean installInProgress = new AtomicBoolean(false);
    private final AtomicBoolean receiverRegistered = new AtomicBoolean(false);
    private final Object installLock = new Object();

    private volatile boolean plusMenuEntryEnabled = true;
    private volatile XposedInterface.HookHandle attachHandle;
    private volatile XposedInterface.HookHandle onCreateHandle;
    private volatile ClassLoader targetClassLoader;
    private volatile String targetApkPath;
    private volatile String processName = "";
    private volatile String weChatVersionDesc = "未知";
    private volatile Application hostApp;
    private volatile BroadcastReceiver toggleReceiver;

    private final SettingsMenuHook.Callback menuCallback = new SettingsMenuHook.Callback() {
        @Override
        public String getProcessName() {
            return processName;
        }

        @Override
        public String getWeChatVersionDesc() {
            return weChatVersionDesc;
        }

        @Override
        public boolean isAntiRevokeEnabled() {
            return antiRevokeHook.isEnabled();
        }

        @Override
        public void setAntiRevokeEnabled(Context context, boolean enabled) {
            setEnabledFromUi(context, enabled);
        }

        @Override
        public String getAntiRevokeTipTemplate() {
            return antiRevokeHook.getTipTemplate();
        }

        @Override
        public void setAntiRevokeTipTemplate(Context context, String template) {
            antiRevokeHook.setTipTemplate(template);
            String effective = antiRevokeHook.getTipTemplate();
            persistStringPref(context, KEY_ANTI_REVOKE_TIP, effective);
            broadcastAntiRevokeSync(context);
        }

        @Override
        public boolean isSnsLongShotEnabled() {
            return snsLongShotHook.isLongShotEnabled();
        }

        @Override
        public void setSnsLongShotEnabled(Context context, boolean enabled) {
            snsLongShotHook.setLongShotEnabled(enabled);
            persistBooleanPref(context, KEY_LONG_SHOT_ENABLED, enabled);
        }

        @Override
        public boolean isSnsVideoForwardEnabled() {
            return snsLongShotHook.isVideoForwardEnabled();
        }

        @Override
        public void setSnsVideoForwardEnabled(Context context, boolean enabled) {
            snsLongShotHook.setVideoForwardEnabled(enabled);
            persistBooleanPref(context, KEY_VIDEO_FORWARD_ENABLED, enabled);
        }

        @Override
        public boolean isChatMenuPurifyEnabled() {
            return chatMenuPurifyHook.isPurifyEnabled();
        }

        @Override
        public void setChatMenuPurifyEnabled(Context context, boolean enabled) {
            chatMenuPurifyHook.setPurifyEnabled(enabled);
            persistBooleanPref(context, KEY_MENU_PURIFY_ENABLED, enabled);
        }

        @Override
        public Set<String> getHiddenChatMenuTitles() {
            return chatMenuPurifyHook.getHiddenMenuTitles();
        }

        @Override
        public void setHiddenChatMenuTitles(Context context, Set<String> titles) {
            chatMenuPurifyHook.setHiddenMenuTitles(titles);
            persistStringSetPref(context, KEY_HIDDEN_MENU_TITLES, chatMenuPurifyHook.getHiddenMenuTitles());
        }

        @Override
        public List<String> getPurifyCandidateTitles(Context context) {
            return chatMenuPurifyHook.getPurifyCandidateTitles(context);
        }

        @Override
        public boolean isVoiceForwardEnabled() {
            return voiceForwardHook.isEnabled();
        }

        @Override
        public void setVoiceForwardEnabled(Context context, boolean enabled) {
            voiceForwardHook.setEnabled(enabled);
            persistBooleanPref(context, KEY_VOICE_FORWARD_ENABLED, enabled);
        }

        @Override
        public boolean isDiceRpsEnabled() {
            return diceRpsHook.isEnabled();
        }

        @Override
        public void setDiceRpsEnabled(Context context, boolean enabled) {
            diceRpsHook.setEnabled(enabled);
            persistBooleanPref(context, KEY_DICE_RPS_ENABLED, enabled);
        }

        @Override
        public int getDiceRpsMode() {
            return diceRpsHook.getMode();
        }

        @Override
        public void setDiceRpsMode(Context context, int mode) {
            diceRpsHook.setMode(mode);
            persistIntPref(context, KEY_DICE_RPS_MODE, diceRpsHook.getMode());
        }

        @Override
        public int getPresetDice() {
            return diceRpsHook.getPresetDice();
        }

        @Override
        public void setPresetDice(Context context, int value) {
            diceRpsHook.setPresetDice(value);
            persistIntPref(context, KEY_DICE_VALUE, diceRpsHook.getPresetDice());
        }

        @Override
        public int getPresetRps() {
            return diceRpsHook.getPresetRps();
        }

        @Override
        public void setPresetRps(Context context, int value) {
            diceRpsHook.setPresetRps(value);
            persistIntPref(context, KEY_RPS_VALUE, diceRpsHook.getPresetRps());
        }

        @Override
        public String getDiceRpsCompactSummary() {
            return diceRpsHook.getCompactSummary();
        }

        @Override
        public boolean isBottomTabPurifyEnabled() {
            return bottomTabPurifyHook.isEnabled();
        }

        @Override
        public boolean isBottomTabHideDiscover() {
            return bottomTabPurifyHook.isHideDiscover();
        }

        @Override
        public boolean isBottomTabHideContacts() {
            return bottomTabPurifyHook.isHideContacts();
        }

        @Override
        public boolean isBottomTabHideAll() {
            return bottomTabPurifyHook.isHideAll();
        }

        @Override
        public void setBottomTabPurifyConfig(
                Context context, boolean enabled, boolean hideDiscover, boolean hideContacts, boolean hideAll) {
            bottomTabPurifyHook.updateConfig(enabled, hideDiscover, hideContacts, hideAll);
            persistBooleanPref(context, KEY_BOTTOM_TAB_PURIFY, enabled);
            persistBooleanPref(context, KEY_BOTTOM_TAB_HIDE_DISCOVER, hideDiscover);
            persistBooleanPref(context, KEY_BOTTOM_TAB_HIDE_CONTACTS, hideContacts);
            persistBooleanPref(context, KEY_BOTTOM_TAB_HIDE_ALL, hideAll);
        }

        @Override
        public String getBottomTabCompactSummary() {
            return bottomTabPurifyHook.getCompactSummary();
        }

        @Override
        public boolean isPlusMenuEntryEnabled() {
            return plusMenuEntryEnabled;
        }

        @Override
        public void setPlusMenuEntryEnabled(Context context, boolean enabled) {
            plusMenuEntryEnabled = enabled;
            settingsMenuHook.setPlusMenuEntryEnabled(enabled);
            persistBooleanPref(context, KEY_PLUS_MENU_ENTRY, enabled);
        }

        @Override
        public String getDexCacheDiag() {
            return DexCacheStore.getDiagSummary();
        }

        @Override
        public String getStatusSummary() {
            return antiRevokeHook.getStatusSummary()
                    + "\n" + snsLongShotHook.getStatusSummary()
                    + "\n" + chatMenuPurifyHook.getStatusSummary()
                    + "\n" + voiceForwardHook.getStatusSummary()
                    + "\n" + diceRpsHook.getStatusSummary()
                    + "\n" + bottomTabPurifyHook.getStatusSummary();
        }

        @Override
        public String getSanitizedDiagSummary() {
            return "模块版本：1.2.1 (libxposed API 102)\n"
                    + "当前进程：" + processName + "\n"
                    + "微信版本：" + weChatVersionDesc + "\n"
                    + "DexKit 缓存：" + DexCacheStore.getDiagSummary() + "\n\n"
                    + antiRevokeHook.getSanitizedStatusSummary()
                    + "\n" + snsLongShotHook.getSanitizedStatusSummary()
                    + "\n" + chatMenuPurifyHook.getSanitizedStatusSummary()
                    + "\n" + voiceForwardHook.getSanitizedStatusSummary()
                    + "\n" + diceRpsHook.getSanitizedStatusSummary()
                    + "\n" + bottomTabPurifyHook.getSanitizedStatusSummary();
        }

        @Override
        public boolean retryInstall(Application app) {
            return reinstallHooks(app);
        }
    };

    public WxHelperLiteModule() {
        super();
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        super.onModuleLoaded(param);
        this.processName = param.getProcessName();
        log(Log.INFO, TAG, "onModuleLoaded: process=" + processName);
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        super.onPackageReady(param);
        String pkgName = param.getApplicationInfo() != null
                ? param.getApplicationInfo().packageName
                : param.getPackageName();
        if (!TARGET_PACKAGE.equals(pkgName)) {
            return;
        }
        if (!isSupportedProcess(processName)) {
            log(Log.INFO, TAG, "Skip unsupported WeChat process: " + processName);
            return;
        }

        this.targetClassLoader = param.getClassLoader();
        this.targetApkPath = param.getApplicationInfo().sourceDir;
        log(Log.INFO, TAG, "onPackageReady: process=" + processName + ", apk=" + targetApkPath);

        if (TARGET_PACKAGE.equals(processName)) {
            settingsMenuHook.install(this, targetClassLoader, menuCallback);
        }

        Application existingApp = currentApplication();
        if (existingApp != null) {
            installWithApplication(existingApp);
            return;
        }

        hookApplicationLifecycle();
    }

    private void hookApplicationLifecycle() {
        try {
            Method attachMethod = Application.class.getDeclaredMethod("attach", Context.class);
            this.attachHandle = hook(attachMethod)
                    .setId("wx-helper-lite.application-attach")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self instanceof Application) {
                            installWithApplication((Application) self);
                        }
                        return result;
                    });
            log(Log.INFO, TAG, "Hooked Application.attach");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook Application.attach", t);
        }

        try {
            Method onCreateMethod = Application.class.getDeclaredMethod("onCreate");
            this.onCreateHandle = hook(onCreateMethod)
                    .setId("wx-helper-lite.application-oncreate")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self instanceof Application) {
                            installWithApplication((Application) self);
                        }
                        return result;
                    });
            log(Log.INFO, TAG, "Hooked Application.onCreate");
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to hook Application.onCreate", t);
        }

        if (this.attachHandle == null && this.onCreateHandle == null && targetClassLoader != null) {
            dispatchAsyncInstall(null, targetClassLoader, targetApkPath);
        }
    }

    private void installWithApplication(Application app) {
        this.hostApp = app;
        loadAndSyncPrefs(app);
        registerToggleReceiver(app);

        ClassLoader realCl = app.getClassLoader() != null ? app.getClassLoader() : targetClassLoader;
        this.targetClassLoader = realCl;
        logWeChatVersion(app);

        if (TARGET_PACKAGE.equals(processName)) {
            if (!settingsMenuHook.isSettingsClassesHooked()) {
                settingsMenuHook.install(this, realCl, menuCallback);
            }
            settingsMenuHook.installLifecycleFallback(this, app, menuCallback);
            bottomTabPurifyHook.install(app);
        }

        if (installed.get()) {
            return;
        }
        dispatchAsyncInstall(app, realCl, targetApkPath);
    }

    private void dispatchAsyncInstall(
            final Application app, final ClassLoader cl, final String apkPath) {
        if (cl == null || installed.get() || !installInProgress.compareAndSet(false, true)) {
            return;
        }
        Thread initThread = new Thread(() -> {
            try {
                installHooksInternal(app, cl, apkPath, false);
            } catch (Throwable t) {
                log(Log.WARN, TAG, "Async hook install failed", t);
            } finally {
                installInProgress.set(false);
            }
        }, "wx-helper-lite-init");
        initThread.setDaemon(true);
        initThread.start();
    }

    private boolean installHooksInternal(
            Application app, ClassLoader cl, String apkPath, boolean forceReinstall) {
        synchronized (installLock) {
            if (!forceReinstall && installed.get()) {
                return true;
            }
            if (cl == null) {
                return false;
            }
            long startMs = SystemClock.elapsedRealtime();
            boolean ok;
            boolean snsOk = false;
            boolean purifyOk = false;
            boolean voiceOk = false;
            boolean diceOk = false;

            try (DexResolver shared = new DexResolver(this, cl, apkPath)) {
                ok = antiRevokeHook.install(this, cl, apkPath, shared);
                if (ok) {
                    installed.set(true);
                    releaseLifecycleHooks();
                } else {
                    installed.set(false);
                    if (DexCacheStore.getMissCount() > 0 && app != null) {
                        DexCacheStore.clear(app);
                    }
                }
                if (TARGET_PACKAGE.equals(processName)) {
                    snsOk = (forceReinstall || !snsLongShotHook.isInstalled())
                            ? snsLongShotHook.install(this, cl, apkPath, shared)
                            : true;
                    purifyOk = (forceReinstall || !chatMenuPurifyHook.isInstalled())
                            ? chatMenuPurifyHook.install(this, cl, apkPath, shared)
                            : true;
                    voiceOk = (forceReinstall || !voiceForwardHook.isInstalled())
                            ? voiceForwardHook.install(this, cl, apkPath, shared)
                            : true;
                    diceOk = (forceReinstall || !diceRpsHook.isInstalled())
                            ? diceRpsHook.install(this, cl, apkPath, shared)
                            : true;
                }
            }

            long elapsedMs = SystemClock.elapsedRealtime() - startMs;
            log(Log.INFO, TAG, "Hook install pass completed in " + elapsedMs + "ms"
                    + " (process=" + processName
                    + ", ok=" + ok
                    + ", cache=" + DexCacheStore.getDiagSummary() + ")");
            if (TARGET_PACKAGE.equals(processName)) {
                return ok || snsOk || purifyOk || voiceOk || diceOk;
            }
            return ok;
        }
    }

    private boolean reinstallHooks(Application app) {
        Application targetApp = app != null ? app : this.hostApp;
        ClassLoader cl = targetApp != null && targetApp.getClassLoader() != null
                ? targetApp.getClassLoader()
                : this.targetClassLoader;
        if (targetApp != null) {
            logWeChatVersion(targetApp);
            DexCacheStore.clear(targetApp);
        }
        if (cl == null) {
            return false;
        }
        this.targetClassLoader = cl;
        return installHooksInternal(targetApp, cl, targetApkPath, true);
    }

    private void loadAndSyncPrefs(Context context) {
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            antiRevokeHook.setEnabled(sp.getBoolean(KEY_ENABLED, true));
            antiRevokeHook.setTipTemplate(sp.getString(KEY_ANTI_REVOKE_TIP, AntiRevokeHook.DEFAULT_TIP_TEMPLATE));
            snsLongShotHook.setLongShotEnabled(sp.getBoolean(KEY_LONG_SHOT_ENABLED, true));
            snsLongShotHook.setVideoForwardEnabled(sp.getBoolean(KEY_VIDEO_FORWARD_ENABLED, true));
            chatMenuPurifyHook.setPurifyEnabled(sp.getBoolean(KEY_MENU_PURIFY_ENABLED, false));
            Set<String> hidden = sp.getStringSet(KEY_HIDDEN_MENU_TITLES, null);
            chatMenuPurifyHook.setHiddenMenuTitles(hidden != null ? new HashSet<>(hidden) : new HashSet<>());
            voiceForwardHook.setEnabled(sp.getBoolean(KEY_VOICE_FORWARD_ENABLED, true));
            diceRpsHook.setEnabled(sp.getBoolean(KEY_DICE_RPS_ENABLED, false));
            diceRpsHook.setMode(sp.getInt(KEY_DICE_RPS_MODE, DiceRpsHook.MODE_DIALOG));
            diceRpsHook.setPresetDice(sp.getInt(KEY_DICE_VALUE, 5));
            diceRpsHook.setPresetRps(sp.getInt(KEY_RPS_VALUE, 1));
            bottomTabPurifyHook.updateConfig(
                    sp.getBoolean(KEY_BOTTOM_TAB_PURIFY, false),
                    sp.getBoolean(KEY_BOTTOM_TAB_HIDE_DISCOVER, true),
                    sp.getBoolean(KEY_BOTTOM_TAB_HIDE_CONTACTS, false),
                    sp.getBoolean(KEY_BOTTOM_TAB_HIDE_ALL, false));
            plusMenuEntryEnabled = sp.getBoolean(KEY_PLUS_MENU_ENTRY, true);
            settingsMenuHook.setPlusMenuEntryEnabled(plusMenuEntryEnabled);
        } catch (Throwable ignored) {
        }
    }

    private void persistBooleanPref(Context context, String key, boolean value) {
        try {
            Context appCtx = context != null && context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (appCtx != null) {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean(key, value)
                        .apply();
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to persist pref: " + key, t);
        }
    }

    private void persistIntPref(Context context, String key, int value) {
        try {
            Context appCtx = context != null && context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (appCtx != null) {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putInt(key, value)
                        .apply();
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to persist int pref: " + key, t);
        }
    }

    private void persistStringPref(Context context, String key, String value) {
        try {
            Context appCtx = context != null && context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (appCtx != null) {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(key, value)
                        .apply();
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to persist string pref: " + key, t);
        }
    }

    private void persistStringSetPref(Context context, String key, Set<String> values) {
        try {
            Context appCtx = context != null && context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (appCtx != null) {
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putStringSet(key, new HashSet<>(values))
                        .apply();
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to persist string-set pref: " + key, t);
        }
    }

    private void setEnabledFromUi(Context context, boolean enabled) {
        antiRevokeHook.setEnabled(enabled);
        persistBooleanPref(context, KEY_ENABLED, enabled);
        broadcastAntiRevokeSync(context);
    }

    private void broadcastAntiRevokeSync(Context context) {
        try {
            Context appCtx = context != null && context.getApplicationContext() != null
                    ? context.getApplicationContext()
                    : context;
            if (appCtx == null) {
                return;
            }
            Intent intent = new Intent(ACTION_TOGGLE_CHANGED);
            intent.setPackage(TARGET_PACKAGE);
            intent.putExtra(KEY_ENABLED, antiRevokeHook.isEnabled());
            intent.putExtra(KEY_ANTI_REVOKE_TIP, antiRevokeHook.getTipTemplate());
            appCtx.sendBroadcast(intent);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to broadcast anti-revoke sync", t);
        }
    }

    private void registerToggleReceiver(Application app) {
        if (!receiverRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent != null && ACTION_TOGGLE_CHANGED.equals(intent.getAction())) {
                        boolean enabled = intent.getBooleanExtra(KEY_ENABLED, true);
                        antiRevokeHook.setEnabled(enabled);
                        String tip = intent.getStringExtra(KEY_ANTI_REVOKE_TIP);
                        if (tip != null) {
                            antiRevokeHook.setTipTemplate(tip);
                        }
                        log(Log.INFO, TAG, "Synced anti-revoke enabled=" + enabled + " in " + processName);
                    }
                }
            };
            IntentFilter filter = new IntentFilter(ACTION_TOGGLE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
            this.toggleReceiver = receiver;
        } catch (Throwable t) {
            receiverRegistered.set(false);
            log(Log.WARN, TAG, "Failed to register toggle receiver", t);
        }
    }

    private void unregisterToggleReceiver() {
        BroadcastReceiver r = this.toggleReceiver;
        this.toggleReceiver = null;
        Application app = this.hostApp;
        if (r != null && app != null) {
            try {
                app.unregisterReceiver(r);
            } catch (Throwable ignored) {
            }
        }
        receiverRegistered.set(false);
    }

    private void releaseLifecycleHooks() {
        XposedInterface.HookHandle h1 = this.attachHandle;
        this.attachHandle = null;
        if (h1 != null) {
            try {
                h1.unhook();
            } catch (Throwable ignored) {
            }
        }
        XposedInterface.HookHandle h2 = this.onCreateHandle;
        this.onCreateHandle = null;
        if (h2 != null) {
            try {
                h2.unhook();
            } catch (Throwable ignored) {
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void logWeChatVersion(Application app) {
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(TARGET_PACKAGE, 0);
            long verCode = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            this.weChatVersionDesc = pi.versionName + " (" + verCode + ")";
            String effectiveApk = !TextUtils.isEmpty(targetApkPath)
                    ? targetApkPath
                    : (pi.applicationInfo != null ? pi.applicationInfo.sourceDir : "");
            if (TextUtils.isEmpty(targetApkPath) && !TextUtils.isEmpty(effectiveApk)) {
                this.targetApkPath = effectiveApk;
            }
            DexCacheStore.init(app, processName, verCode, effectiveApk);
            log(Log.INFO, TAG, "Detected WeChat version: " + weChatVersionDesc);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "Failed to read WeChat PackageInfo", t);
        }
    }

    private static Application currentApplication() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Method m = atClass.getDeclaredMethod("currentApplication");
            m.setAccessible(true);
            Object app = m.invoke(null);
            return app instanceof Application ? (Application) app : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        param.setSavedInstanceState(new Object[] { targetClassLoader, targetApkPath, processName });
        uninstallAllHooks();
        return true;
    }

    private void uninstallAllHooks() {
        installed.set(false);
        installInProgress.set(false);
        releaseLifecycleHooks();
        unregisterToggleReceiver();
        settingsMenuHook.uninstall();
        antiRevokeHook.uninstall();
        snsLongShotHook.uninstall();
        chatMenuPurifyHook.uninstall();
        voiceForwardHook.uninstall();
        diceRpsHook.uninstall();
        bottomTabPurifyHook.uninstall();
    }

    @Override
    public void onHotReloaded(HotReloadedParam param) {
        List<XposedInterface.HookHandle> oldHandles = param.getOldHookHandles();
        if (oldHandles != null) {
            for (XposedInterface.HookHandle handle : oldHandles) {
                try {
                    handle.unhook();
                } catch (Throwable ignored) {
                }
            }
        }

        uninstallAllHooks();

        Object saved = param.getSavedInstanceState();
        if (saved instanceof Object[]) {
            Object[] state = (Object[]) saved;
            if (state.length >= 3) {
                if (state[0] instanceof ClassLoader) {
                    this.targetClassLoader = (ClassLoader) state[0];
                }
                if (state[1] instanceof String) {
                    this.targetApkPath = (String) state[1];
                }
                if (state[2] instanceof String) {
                    this.processName = (String) state[2];
                }
            }
        }

        if (!isSupportedProcess(processName)) {
            return;
        }

        Application existingApp = currentApplication();
        if (existingApp != null) {
            log(Log.INFO, TAG, "onHotReloaded: reinstalling with active Application");
            installWithApplication(existingApp);
        } else if (targetClassLoader != null) {
            log(Log.INFO, TAG, "onHotReloaded: reinstalling with saved ClassLoader");
            if (TARGET_PACKAGE.equals(processName)) {
                settingsMenuHook.install(this, targetClassLoader, menuCallback);
            }
            dispatchAsyncInstall(this.hostApp, targetClassLoader, targetApkPath);
        }
    }

    private static boolean isSupportedProcess(String proc) {
        return TARGET_PACKAGE.equals(proc) || PUSH_PROCESS.equals(proc);
    }
}
