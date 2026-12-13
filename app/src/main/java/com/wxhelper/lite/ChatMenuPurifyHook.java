package com.wxhelper.lite;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

final class ChatMenuPurifyHook {

    private static final String TAG = "WxHelperLite";
    private static final String ANCHOR_POPUP_SHOW = "is swiping, PASS tryShow";
    private static final String CLS_MM_POPUP_MENU = "com.tencent.mm.ui.widget.menu.MMPopupMenu";
    private static final String SNS_UI_PREFIX = "com.tencent.mm.plugin.sns.ui.";
    private static final String PREFS_OBSERVED = "wx_helper_lite_observed_menus";
    private static final String KEY_OBSERVED_SET = "titles";

    static final List<String> DEFAULT_PURIFY_CANDIDATES = Collections.unmodifiableList(Arrays.asList(
            "提醒", "搜一搜", "从当前听", "翻译", "收藏", "多选", "引用",
            "听筒播放", "扬声器播放", "转为文字", "编辑", "撤回",
            "存表情", "添加到表情", "保存到手机", "设为浮窗", "复制", "转发", "删除"
    ));

    static final List<String> RECOMMENDED_PURIFY_TITLES = Collections.unmodifiableList(Arrays.asList(
            "搜一搜", "从当前听", "翻译", "收藏"
    ));

    private static final Set<String> CHAT_MENU_TITLES = new HashSet<>(Arrays.asList(
            "复制", "转发", "收藏", "删除", "多选", "引用", "提醒", "翻译",
            "听筒播放", "扬声器播放", "转为文字", "撤回", "编辑",
            "搜一搜", "从当前听", "存表情", "添加到表情", "保存到手机"
    ));

    private static final Set<String> EXCLUDED_MENU_TITLES = new HashSet<>(Arrays.asList(
            "动态长截图", "伪集赞", "伪评论",
            "标为已读", "标为未读", "置顶聊天", "取消置顶",
            "消息免打扰", "取消免打扰", "删除该聊天", "不显示该聊天"
    ));

    private final List<XposedInterface.HookHandle> activeHandles = new ArrayList<>();
    private final Set<String> hiddenMenuTitles = Collections.synchronizedSet(new HashSet<String>());
    private final Set<String> observedMenuTitles = Collections.synchronizedSet(new LinkedHashSet<String>());

    private volatile String hookStatus = "未初始化";
    private volatile String lastPurifyInfo = "未触发";
    private volatile boolean purifyEnabled = false;
    private volatile boolean installed;

    synchronized boolean install(XposedModule module, ClassLoader classLoader, String apkPath) {
        return install(module, classLoader, apkPath, null);
    }

    synchronized boolean install(
            XposedModule module, ClassLoader classLoader, String apkPath, DexResolver sharedResolver) {
        uninstall();
        if (module == null || classLoader == null) {
            this.hookStatus = "缺少参数";
            return false;
        }

        Class<?> popupClass = null;
        Method anchorMethod = null;
        if (sharedResolver != null) {
            try {
                anchorMethod = sharedResolver.findMethodByString(ANCHOR_POPUP_SHOW);
                if (anchorMethod != null) {
                    popupClass = anchorMethod.getDeclaringClass();
                }
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "ChatMenuPurifyHook DexResolver error", t);
            }
        } else if (apkPath != null && !apkPath.isEmpty()) {
            try (DexResolver resolver = new DexResolver(module, classLoader, apkPath)) {
                anchorMethod = resolver.findMethodByString(ANCHOR_POPUP_SHOW);
                if (anchorMethod != null) {
                    popupClass = anchorMethod.getDeclaringClass();
                }
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "ChatMenuPurifyHook DexResolver error", t);
            }
        }

        if (popupClass == null) {
            try {
                popupClass = classLoader.loadClass(CLS_MM_POPUP_MENU);
            } catch (Throwable ignored) {
            }
        }

        if (popupClass == null) {
            this.hookStatus = "未定位 MMPopupMenu";
            return false;
        }

        Set<Method> targets = new HashSet<>();
        for (Method m : popupClass.getDeclaredMethods()) {
            if (m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if ("tryShow".equals(m.getName()) && m.getReturnType() == boolean.class) {
                targets.add(m);
            }
        }
        if (anchorMethod != null) {
            targets.add(anchorMethod);
        }

        int hookedCount = 0;
        for (Method m : targets) {
            try {
                final int idx = hookedCount;
                XposedInterface.HookHandle h = module.hook(m)
                        .setId("wx-helper-lite.chat-menu.tryshow-" + idx)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                onBeforePopupShow(chain.getThisObject());
                            } catch (Throwable t) {
                                module.log(Log.WARN, TAG, "chat menu purify error", t);
                            }
                            return chain.proceed();
                        });
                activeHandles.add(h);
                hookedCount++;
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "hook chat popup failed: " + m, t);
            }
        }

        this.installed = hookedCount > 0;
        this.hookStatus = hookedCount > 0 ? "已就绪" : "Hook 失败";
        return this.installed;
    }

    private void onBeforePopupShow(Object popupMenu) {
        if (popupMenu == null || !purifyEnabled) {
            return;
        }
        Menu menu = SnsLongScreenshotHook.findMenuFieldValue(popupMenu);
        if (menu == null || !isChatMessageMenu(menu)) {
            return;
        }
        Activity activity = SnsLongScreenshotHook.findActivityFromObject(popupMenu);
        if (activity != null && (activity.isFinishing() || activity.getClass().getName().startsWith(SNS_UI_PREFIX))) {
            return;
        }
        recordObservedMenuTitles(activity, menu);
        purifyChatMenu(menu);
    }

    private void recordObservedMenuTitles(Context context, Menu menu) {
        if (menu == null) {
            return;
        }
        boolean addedNew = false;
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (item == null || item.getTitle() == null) {
                continue;
            }
            String title = item.getTitle().toString().trim();
            if (title.isEmpty() || VoiceForwardHook.MENU_TITLE.equals(title)) {
                continue;
            }
            if (observedMenuTitles.add(title)) {
                addedNew = true;
            }
        }
        if (addedNew && context != null) {
            try {
                SharedPreferences sp = context.getSharedPreferences(PREFS_OBSERVED, Context.MODE_PRIVATE);
                Set<String> stored = sp.getStringSet(KEY_OBSERVED_SET, null);
                Set<String> merged = stored != null ? new LinkedHashSet<>(stored) : new LinkedHashSet<>();
                int before = merged.size();
                synchronized (observedMenuTitles) {
                    merged.addAll(observedMenuTitles);
                }
                if (merged.size() > before) {
                    sp.edit().putStringSet(KEY_OBSERVED_SET, merged).apply();
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private void purifyChatMenu(Menu menu) {
        Set<String> toHide;
        synchronized (hiddenMenuTitles) {
            if (hiddenMenuTitles.isEmpty()) {
                return;
            }
            toHide = new HashSet<>(hiddenMenuTitles);
        }

        int total = menu.size();
        if (total <= 1) {
            return;
        }
        int remaining = total;
        int removed = 0;
        for (int i = total - 1; i >= 0 && remaining > 1; i--) {
            MenuItem item = menu.getItem(i);
            if (item == null || item.getTitle() == null) {
                continue;
            }
            String title = item.getTitle().toString().trim();
            if (toHide.contains(title)) {
                menu.removeItem(item.getItemId());
                remaining--;
                removed++;
            }
        }

        boolean stillContainsHidden = false;
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (item != null && item.getTitle() != null && toHide.contains(item.getTitle().toString().trim())) {
                stillContainsHidden = true;
                break;
            }
        }
        if (stillContainsHidden) {
            removed += removeMenuItemsReflectively(menu, toHide);
        }
        this.lastPurifyInfo = "已隐藏 " + removed + " 项";
    }

    private static int removeMenuItemsReflectively(Menu menu, Set<String> toHide) {
        int removed = 0;
        for (Class<?> cls = menu.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !List.class.isAssignableFrom(f.getType())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(menu);
                    if (!(val instanceof List)) {
                        continue;
                    }
                    List<?> list = (List<?>) val;
                    if (list.size() <= 1) {
                        continue;
                    }
                    boolean hasMenuItems = false;
                    for (Object elem : list) {
                        if (elem instanceof MenuItem) {
                            hasMenuItems = true;
                            break;
                        }
                    }
                    if (!hasMenuItems) {
                        continue;
                    }
                    Iterator<?> it = list.iterator();
                    int remaining = list.size();
                    while (it.hasNext() && remaining > 1) {
                        Object elem = it.next();
                        if (elem instanceof MenuItem) {
                            CharSequence cs = ((MenuItem) elem).getTitle();
                            if (cs != null && toHide.contains(cs.toString().trim())) {
                                it.remove();
                                remaining--;
                                removed++;
                            }
                        }
                    }
                    if (removed > 0) {
                        return removed;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return removed;
    }

    private static boolean isChatMessageMenu(Menu menu) {
        if (menu == null || menu.size() < 2) {
            return false;
        }
        int chatHits = 0;
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (item == null) {
                continue;
            }
            CharSequence titleCs = item.getTitle();
            if (titleCs == null) {
                continue;
            }
            String title = titleCs.toString().trim();
            if (EXCLUDED_MENU_TITLES.contains(title)) {
                return false;
            }
            if (CHAT_MENU_TITLES.contains(title)) {
                chatHits++;
            }
        }
        return chatHits >= 2;
    }

    boolean isPurifyEnabled() {
        return purifyEnabled;
    }

    void setPurifyEnabled(boolean enabled) {
        this.purifyEnabled = enabled;
    }

    Set<String> getHiddenMenuTitles() {
        synchronized (hiddenMenuTitles) {
            return new HashSet<>(hiddenMenuTitles);
        }
    }

    void setHiddenMenuTitles(Set<String> titles) {
        synchronized (hiddenMenuTitles) {
            hiddenMenuTitles.clear();
            if (titles != null) {
                for (String s : titles) {
                    if (s != null) {
                        String trimmed = s.trim();
                        if (!trimmed.isEmpty()) {
                            hiddenMenuTitles.add(trimmed);
                        }
                    }
                }
            }
        }
    }

    List<String> getPurifyCandidateTitles(Context context) {
        LinkedHashSet<String> merged = new LinkedHashSet<>(DEFAULT_PURIFY_CANDIDATES);
        if (context != null) {
            try {
                SharedPreferences sp = context.getSharedPreferences(PREFS_OBSERVED, Context.MODE_PRIVATE);
                Set<String> stored = sp.getStringSet(KEY_OBSERVED_SET, null);
                if (stored != null) {
                    merged.addAll(stored);
                }
            } catch (Throwable ignored) {
            }
        }
        synchronized (observedMenuTitles) {
            merged.addAll(observedMenuTitles);
        }
        synchronized (hiddenMenuTitles) {
            merged.addAll(hiddenMenuTitles);
        }
        merged.remove(VoiceForwardHook.MENU_TITLE);
        return new ArrayList<>(merged);
    }

    boolean isInstalled() {
        return installed;
    }

    String getStatusSummary() {
        int hiddenCount = hiddenMenuTitles.size();
        return "聊天菜单净化：" + hookStatus
                + "（开关：" + (purifyEnabled ? "开启" : "关闭")
                + "，已隐藏 " + hiddenCount + " 项 / " + lastPurifyInfo + "）";
    }

    String getSanitizedStatusSummary() {
        return getStatusSummary();
    }

    synchronized void uninstall() {
        for (XposedInterface.HookHandle handle : activeHandles) {
            try {
                handle.unhook();
            } catch (Throwable ignored) {
            }
        }
        activeHandles.clear();
        installed = false;
    }
}
