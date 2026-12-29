package com.wxhelper.lite;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure local UI purifier for WeChat bottom tab bar in LauncherUI.
 * Never allows hiding "微信" or "我" individually; supports hiding "发现", "通讯录", or the entire bar.
 */
final class BottomTabPurifyHook {

    private static final String CLS_LAUNCHER_UI = "com.tencent.mm.ui.LauncherUI";
    private static final int MAX_BFS_NODES = 600;

    private static final Set<String> TAB_CHATS = new HashSet<>(Arrays.asList("微信", "WeChat", "Chats"));
    private static final Set<String> TAB_CONTACTS = new HashSet<>(Arrays.asList("通讯录", "通訊錄", "Contacts"));
    private static final Set<String> TAB_DISCOVER = new HashSet<>(Arrays.asList("发现", "發現", "Discover"));
    private static final Set<String> TAB_ME = new HashSet<>(Arrays.asList("我", "Me"));

    private volatile boolean enabled;
    private volatile boolean hideDiscover = true;
    private volatile boolean hideContacts;
    private volatile boolean hideAll;
    private volatile String containerDiag = "未定位";

    private Application registeredApp;
    private Application.ActivityLifecycleCallbacks lifecycleCallbacks;
    private WeakReference<Activity> launcherRef = new WeakReference<>(null);
    private WeakReference<ViewGroup> tabBarRef = new WeakReference<>(null);
    private View.OnLayoutChangeListener layoutListener;
    private boolean applying;

    synchronized void install(Application app) {
        if (app == null || lifecycleCallbacks != null) {
            return;
        }
        Application.ActivityLifecycleCallbacks cb = new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            }

            @Override
            public void onActivityStarted(Activity activity) {
                trackAndApply(activity);
            }

            @Override
            public void onActivityResumed(Activity activity) {
                trackAndApply(activity);
            }

            @Override
            public void onActivityPaused(Activity activity) {
            }

            @Override
            public void onActivityStopped(Activity activity) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            }

            @Override
            public void onActivityDestroyed(Activity activity) {
                Activity tracked = launcherRef.get();
                if (tracked == activity) {
                    detachLayoutListener();
                    launcherRef = new WeakReference<>(null);
                    tabBarRef = new WeakReference<>(null);
                }
            }
        };
        app.registerActivityLifecycleCallbacks(cb);
        this.registeredApp = app;
        this.lifecycleCallbacks = cb;
    }

    private void trackAndApply(Activity activity) {
        if (activity == null || !CLS_LAUNCHER_UI.equals(activity.getClass().getName())) {
            return;
        }
        launcherRef = new WeakReference<>(activity);
        if (activity.getWindow() == null) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        decor.post(() -> applyOnActivity(activity));
        if (enabled) {
            decor.postDelayed(() -> applyOnActivity(activity), 260L);
        }
    }

    boolean isEnabled() {
        return enabled;
    }

    boolean isHideDiscover() {
        return hideDiscover;
    }

    boolean isHideContacts() {
        return hideContacts;
    }

    boolean isHideAll() {
        return hideAll;
    }

    void updateConfig(boolean enabled, boolean hideDiscover, boolean hideContacts, boolean hideAll) {
        this.enabled = enabled;
        this.hideDiscover = hideDiscover;
        this.hideContacts = hideContacts;
        this.hideAll = hideAll;
        Activity activity = launcherRef.get();
        if (activity != null && !activity.isFinishing() && !activity.isDestroyed() && activity.getWindow() != null) {
            activity.getWindow().getDecorView().post(() -> applyOnActivity(activity));
        } else if (!enabled) {
            detachLayoutListener();
        }
    }

    void setEnabled(boolean enabled) {
        updateConfig(enabled, hideDiscover, hideContacts, hideAll);
    }

    private void applyOnActivity(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || applying) {
            return;
        }
        View content = activity.findViewById(android.R.id.content);
        if (content == null) {
            return;
        }
        ViewGroup bar = tabBarRef.get();
        if (bar == null || !bar.isAttachedToWindow()) {
            bar = findBottomTabBar(content);
            if (bar != null) {
                tabBarRef = new WeakReference<>(bar);
                containerDiag = bar.getClass().getSimpleName();
            }
        }
        if (bar == null) {
            if (!enabled) {
                detachLayoutListener();
            }
            return;
        }
        applying = true;
        try {
            if (!enabled) {
                detachLayoutListener();
                restoreAll(bar);
                return;
            }
            attachLayoutListener(bar);
            applyRules(bar);
        } finally {
            applying = false;
        }
    }

    private void applyRules(ViewGroup bar) {
        if (hideAll) {
            // Keep child tabs VISIBLE so re-enabling or disabling restores cleanly.
            for (int i = 0; i < bar.getChildCount(); i++) {
                View child = bar.getChildAt(i);
                if (child.getVisibility() != View.VISIBLE) {
                    child.setVisibility(View.VISIBLE);
                }
            }
            if (bar.getVisibility() != View.GONE) {
                bar.setVisibility(View.GONE);
            }
            return;
        }
        if (bar.getVisibility() != View.VISIBLE) {
            bar.setVisibility(View.VISIBLE);
        }
        for (int i = 0; i < bar.getChildCount(); i++) {
            View child = bar.getChildAt(i);
            int kind = classifyTab(child);
            if (kind == KIND_DISCOVER) {
                int target = hideDiscover ? View.GONE : View.VISIBLE;
                if (child.getVisibility() != target) {
                    child.setVisibility(target);
                }
            } else if (kind == KIND_CONTACTS) {
                int target = hideContacts ? View.GONE : View.VISIBLE;
                if (child.getVisibility() != target) {
                    child.setVisibility(target);
                }
            } else if (kind == KIND_CHATS || kind == KIND_ME) {
                // Never hide "微信" or "我" individually.
                if (child.getVisibility() != View.VISIBLE) {
                    child.setVisibility(View.VISIBLE);
                }
            }
        }
    }

    private static void restoreAll(ViewGroup bar) {
        if (bar.getVisibility() != View.VISIBLE) {
            bar.setVisibility(View.VISIBLE);
        }
        for (int i = 0; i < bar.getChildCount(); i++) {
            View child = bar.getChildAt(i);
            int kind = classifyTab(child);
            if (kind != KIND_OTHER && child.getVisibility() != View.VISIBLE) {
                child.setVisibility(View.VISIBLE);
            }
        }
    }

    private void attachLayoutListener(ViewGroup bar) {
        if (layoutListener != null) {
            return;
        }
        View.OnLayoutChangeListener listener = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (!enabled || applying || !(v instanceof ViewGroup)) {
                return;
            }
            applying = true;
            try {
                applyRules((ViewGroup) v);
            } finally {
                applying = false;
            }
        };
        bar.addOnLayoutChangeListener(listener);
        this.layoutListener = listener;
    }

    private void detachLayoutListener() {
        View.OnLayoutChangeListener listener = this.layoutListener;
        this.layoutListener = null;
        ViewGroup bar = tabBarRef.get();
        if (listener != null && bar != null) {
            try {
                bar.removeOnLayoutChangeListener(listener);
            } catch (Throwable ignored) {
            }
        }
    }

    private static ViewGroup findBottomTabBar(View root) {
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        ViewGroup fallback = null;
        int steps = 0;
        while (!queue.isEmpty() && steps < MAX_BFS_NODES) {
            View v = queue.poll();
            steps++;
            if (!(v instanceof ViewGroup)) {
                continue;
            }
            ViewGroup vg = (ViewGroup) v;
            String clsName = vg.getClass().getName();
            if ((clsName.contains("LauncherUIBottomTabView")
                    || clsName.contains("BottomTabView")
                    || clsName.contains("MainTabView"))
                    && looksLikeHomeTabContainer(vg)) {
                return vg;
            }
            if (fallback == null && vg.getChildCount() == 4 && looksLikeHomeTabContainer(vg)) {
                fallback = vg;
            }
            for (int i = 0; i < vg.getChildCount(); i++) {
                queue.add(vg.getChildAt(i));
            }
        }
        return fallback;
    }

    private static boolean looksLikeHomeTabContainer(ViewGroup vg) {
        int mask = 0;
        for (int i = 0; i < vg.getChildCount(); i++) {
            int kind = classifyTab(vg.getChildAt(i));
            if (kind != KIND_OTHER) {
                mask |= (1 << kind);
            }
        }
        int allFour = (1 << KIND_CHATS) | (1 << KIND_CONTACTS) | (1 << KIND_DISCOVER) | (1 << KIND_ME);
        return (mask & allFour) == allFour;
    }

    private static final int KIND_OTHER = 0;
    private static final int KIND_CHATS = 1;
    private static final int KIND_CONTACTS = 2;
    private static final int KIND_DISCOVER = 3;
    private static final int KIND_ME = 4;

    private static int classifyTab(View tabView) {
        if (tabView == null) {
            return KIND_OTHER;
        }
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(tabView);
        int steps = 0;
        while (!queue.isEmpty() && steps < 24) {
            View v = queue.poll();
            steps++;
            if (v instanceof TextView) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null) {
                    String text = cs.toString().trim();
                    if (TAB_CHATS.contains(text)) return KIND_CHATS;
                    if (TAB_CONTACTS.contains(text)) return KIND_CONTACTS;
                    if (TAB_DISCOVER.contains(text)) return KIND_DISCOVER;
                    if (TAB_ME.contains(text)) return KIND_ME;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return KIND_OTHER;
    }

    String getCompactSummary() {
        if (!enabled) {
            return "未开启";
        }
        if (hideAll) {
            return "隐藏整个底栏";
        }
        List<String> hidden = new ArrayList<>();
        if (hideDiscover) hidden.add("发现");
        if (hideContacts) hidden.add("通讯录");
        if (hidden.isEmpty()) {
            return "未隐藏项";
        }
        StringBuilder sb = new StringBuilder("隐藏：");
        for (int i = 0; i < hidden.size(); i++) {
            if (i > 0) sb.append("、");
            sb.append(hidden.get(i));
        }
        return sb.toString();
    }

    String getStatusSummary() {
        return "底栏净化：已就绪（开关：" + (enabled ? "开启" : "关闭")
                + "，" + getCompactSummary()
                + " | 容器=" + containerDiag + "）";
    }

    String getSanitizedStatusSummary() {
        return getStatusSummary();
    }

    synchronized void uninstall() {
        enabled = false;
        detachLayoutListener();
        ViewGroup bar = tabBarRef.get();
        if (bar != null) {
            try {
                restoreAll(bar);
            } catch (Throwable ignored) {
            }
        }
        Application app = this.registeredApp;
        Application.ActivityLifecycleCallbacks cb = this.lifecycleCallbacks;
        this.registeredApp = null;
        this.lifecycleCallbacks = null;
        if (app != null && cb != null) {
            try {
                app.unregisterActivityLifecycleCallbacks(cb);
            } catch (Throwable ignored) {
            }
        }
        launcherRef = new WeakReference<>(null);
        tabBarRef = new WeakReference<>(null);
    }
}
