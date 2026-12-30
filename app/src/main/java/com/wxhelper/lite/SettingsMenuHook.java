package com.wxhelper.lite;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.widget.AbsListView;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListAdapter;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.IntConsumer;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

final class SettingsMenuHook {

    interface Callback {
        String getProcessName();
        String getWeChatVersionDesc();
        boolean isAntiRevokeEnabled();
        void setAntiRevokeEnabled(Context context, boolean enabled);
        String getAntiRevokeTipTemplate();
        void setAntiRevokeTipTemplate(Context context, String template);
        boolean isSnsLongShotEnabled();
        void setSnsLongShotEnabled(Context context, boolean enabled);
        boolean isSnsVideoForwardEnabled();
        void setSnsVideoForwardEnabled(Context context, boolean enabled);
        boolean isChatMenuPurifyEnabled();
        void setChatMenuPurifyEnabled(Context context, boolean enabled);
        Set<String> getHiddenChatMenuTitles();
        void setHiddenChatMenuTitles(Context context, Set<String> titles);
        List<String> getPurifyCandidateTitles(Context context);
        String getDexCacheDiag();
        String getStatusSummary();
        String getSanitizedDiagSummary();
        boolean isVoiceForwardEnabled();
        void setVoiceForwardEnabled(Context context, boolean enabled);
        boolean isDiceRpsEnabled();
        void setDiceRpsEnabled(Context context, boolean enabled);
        int getDiceRpsMode();
        void setDiceRpsMode(Context context, int mode);
        int getPresetDice();
        void setPresetDice(Context context, int value);
        int getPresetRps();
        void setPresetRps(Context context, int value);
        String getDiceRpsCompactSummary();
        boolean isBottomTabPurifyEnabled();
        boolean isBottomTabHideDiscover();
        boolean isBottomTabHideContacts();
        boolean isBottomTabHideAll();
        void setBottomTabPurifyConfig(Context context, boolean enabled, boolean hideDiscover, boolean hideContacts, boolean hideAll);
        String getBottomTabCompactSummary();
        boolean isPlusMenuEntryEnabled();
        void setPlusMenuEntryEnabled(Context context, boolean enabled);
        boolean retryInstall(Application app);
    }

    private static final String TAG = "WxHelperLite";
    private static final int MENU_ID = 0x574C01;
    private static final String MENU_TITLE = "微信助手 Lite";
    static final String VERSION_LABEL = "v1.2.1";
    private static final String ENTRY_TAG = "wx_helper_lite_settings_entry";
    private static final String ENTRY_TOPBAR_BTN_TAG = "wx_helper_lite_settings_topbar_btn";
    private static final String PLUS_MENU_HEADER_TAG = "wx_helper_lite_plus_header";
    private static final String PLUS_MENU_WRAPPER_TAG = "wx_helper_lite_plus_wrapper";

    private static final String CLS_BASE_SETTING_PREF_UI =
            "com.tencent.mm.plugin.setting.ui.setting_new.base.BaseSettingPrefUI";
    private static final String CLS_MAIN_SETTINGS_UI =
            "com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI";
    private static final String CLS_LEGACY_SETTINGS_UI =
            "com.tencent.mm.plugin.setting.ui.setting.SettingsUI";
    private static final String CLS_MM_ACTIVITY = "com.tencent.mm.ui.MMActivity";
    private static final String CLS_LAUNCHER_UI = "com.tencent.mm.ui.LauncherUI";

    private static final Set<String> PLUS_MENU_KEYWORDS = new HashSet<>(Arrays.asList(
            "发起群聊", "添加朋友", "扫一扫", "收付款", "發起群聊", "新增好友", "掃描",
            "New Chat", "Add Contacts", "Scan", "Money"
    ));
    private static final Set<String> HOME_TAB_TITLES = new HashSet<>(Arrays.asList(
            "微信", "通讯录", "发现", "我", "Chats", "Contacts", "Discover", "Me"
    ));
    private static final Set<String> ROOT_SETTINGS_KEYWORDS = new HashSet<>(Arrays.asList(
            "账号与安全", "帐号与安全", "帳號與安全",
            "新消息通知", "消息通知", "通用", "隐私", "隱私", "朋友权限",
            "关怀模式", "關懷模式", "青少年模式", "未成年人模式",
            "帮助与反馈", "關於微信", "关于微信", "切换账号", "切换帐号",
            "退出", "退出登录", "插件",
            "Account Security", "Notifications", "General", "Privacy", "About"
    ));

    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private final Set<Method> hookedLifecycleMethods = Collections.synchronizedSet(new HashSet<>());
    private final Map<View, List<Runnable>> pendingSettingsScans = new WeakHashMap<>();
    private final Map<PopupWindow, Integer> plusPopupBaseHeights =
            Collections.synchronizedMap(new WeakHashMap<>());
    private final Map<View, Integer> plusListBaseHeights =
            Collections.synchronizedMap(new WeakHashMap<>());

    private volatile Class<?> mmActivityClass;
    private volatile Method addTextOptionMenu;
    private volatile Method removeOptionMenu;
    private volatile WeakReference<Activity> topResumedActivityRef = new WeakReference<>(null);
    private volatile String entryPlaceDiag = "未挂载";
    private volatile String lastObservedActivitySimpleName = "";
    private volatile boolean weChatClassesHooked;
    private volatile boolean settingsEntryAttached;
    private volatile boolean plusMenuHooked;
    private volatile boolean plusMenuEntryEnabled = true;
    private volatile boolean installed;
    private Application registeredApp;
    private Application.ActivityLifecycleCallbacks settingsLifecycleCallbacks;

    void setPlusMenuEntryEnabled(boolean enabled) {
        this.plusMenuEntryEnabled = enabled;
    }

    boolean isSettingsClassesHooked() {
        return weChatClassesHooked;
    }

    synchronized boolean install(XposedModule module, ClassLoader classLoader, Callback callback) {
        if (classLoader == null) {
            return installed;
        }
        if (addTextOptionMenu == null || mmActivityClass == null) {
            try {
                Class<?> mmCls = Class.forName(CLS_MM_ACTIVITY, false, classLoader);
                this.mmActivityClass = mmCls;
                this.addTextOptionMenu = mmCls.getMethod(
                        "addTextOptionMenu",
                        int.class,
                        String.class,
                        MenuItem.OnMenuItemClickListener.class);
                this.removeOptionMenu = mmCls.getMethod("removeOptionMenu", int.class);
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "MMActivity option menu lookup skipped", t);
            }
        }

        boolean settingsHooked = this.weChatClassesHooked;
        if (!settingsHooked) {
            boolean newlyHooked = false;
            newlyHooked |= hookSettingUiLifecycle(
                    module, classLoader, CLS_BASE_SETTING_PREF_UI,
                    "wx-helper-lite.settings-menu.new", callback);
            newlyHooked |= hookSettingUiLifecycle(
                    module, classLoader, CLS_MAIN_SETTINGS_UI,
                    "wx-helper-lite.settings-menu.main", callback);
            newlyHooked |= hookSettingUiLifecycle(
                    module, classLoader, CLS_LEGACY_SETTINGS_UI,
                    "wx-helper-lite.settings-menu.legacy", callback);
            if (newlyHooked) {
                this.weChatClassesHooked = true;
                settingsHooked = true;
            }
        }

        if (!this.plusMenuHooked) {
            hookPlusPopupMenu(module, callback);
        }

        boolean active = settingsHooked || this.plusMenuHooked || (this.settingsLifecycleCallbacks != null);
        this.installed = active;
        if (active) {
            if ("未挂载".equals(this.entryPlaceDiag)) {
                this.entryPlaceDiag = settingsHooked ? "待打开设置页" : "待打开设置页(待补挂微信类)";
            } else if (settingsHooked && "待打开设置页(待补挂微信类)".equals(this.entryPlaceDiag)) {
                this.entryPlaceDiag = "待打开设置页";
            }
            module.log(Log.INFO, TAG, "Settings menu hook install pass (settings=" + settingsHooked
                    + ", plus=" + plusMenuHooked + ", optMenu=" + (addTextOptionMenu != null) + ")");
        } else {
            module.log(Log.WARN, TAG, "No settings UI class found for menu hook");
        }
        return active;
    }

    synchronized void installLifecycleFallback(XposedModule module, Application app, Callback callback) {
        if (app == null || settingsLifecycleCallbacks != null) {
            return;
        }
        try {
            Application.ActivityLifecycleCallbacks cb = new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                    onCandidateSettingsActivity(module, activity, callback);
                }

                @Override
                public void onActivityStarted(Activity activity) {
                    onCandidateSettingsActivity(module, activity, callback);
                }

                @Override
                public void onActivityResumed(Activity activity) {
                    if (activity != null) {
                        topResumedActivityRef = new WeakReference<>(activity);
                        if (!CLS_LAUNCHER_UI.equals(activity.getClass().getName())) {
                            lastObservedActivitySimpleName = activity.getClass().getSimpleName();
                        }
                    }
                    onCandidateSettingsActivity(module, activity, callback);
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
                }
            };
            app.registerActivityLifecycleCallbacks(cb);
            this.registeredApp = app;
            this.settingsLifecycleCallbacks = cb;
            if ("未挂载".equals(this.entryPlaceDiag)
                    || "待打开设置页(待补挂微信类)".equals(this.entryPlaceDiag)) {
                this.entryPlaceDiag = "待打开设置页(生命周期已挂)";
            }
            this.installed = true;
        } catch (Throwable t) {
            if (module != null) {
                module.log(Log.WARN, TAG, "Failed to install settings lifecycle fallback", t);
            }
        }
    }

    private void onCandidateSettingsActivity(XposedModule module, Activity activity, Callback callback) {
        if (mayHostRootSettings(activity)) {
            scheduleSettingsEntryAttachment(module, activity, callback);
        }
    }

    private boolean hookPlusPopupMenu(XposedModule module, Callback callback) {
        boolean hooked = false;
        try {
            Method showAsDropDown = PopupWindow.class.getDeclaredMethod(
                    "showAsDropDown", View.class, int.class, int.class, int.class);
            XposedInterface.HookHandle h1 = module.hook(showAsDropDown)
                    .setId("wx-helper-lite.plus-menu.dropdown")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        Object anchorObj = chain.getArg(0);
                        if (self instanceof PopupWindow) {
                            schedulePlusMenuAttachment(
                                    (PopupWindow) self,
                                    anchorObj instanceof View ? (View) anchorObj : null,
                                    callback);
                        }
                        return result;
                    });
            handles.add(h1);
            hooked = true;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook PopupWindow.showAsDropDown", t);
        }
        try {
            Method showAtLocation = PopupWindow.class.getDeclaredMethod(
                    "showAtLocation", View.class, int.class, int.class, int.class);
            XposedInterface.HookHandle h2 = module.hook(showAtLocation)
                    .setId("wx-helper-lite.plus-menu.location")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        Object parentObj = chain.getArg(0);
                        if (self instanceof PopupWindow) {
                            schedulePlusMenuAttachment(
                                    (PopupWindow) self,
                                    parentObj instanceof View ? (View) parentObj : null,
                                    callback);
                        }
                        return result;
                    });
            handles.add(h2);
            hooked = true;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook PopupWindow.showAtLocation", t);
        }
        this.plusMenuHooked = hooked;
        return hooked;
    }

    private void schedulePlusMenuAttachment(
            PopupWindow popup, View anchorOrParent, Callback callback) {
        if (popup == null) {
            return;
        }
        View contentView = popup.getContentView();
        if (contentView == null) {
            return;
        }
        Activity activity = unwrapActivity(anchorOrParent != null ? anchorOrParent.getContext() : null);
        if (activity == null) {
            activity = unwrapActivity(contentView.getContext());
        }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || !CLS_LAUNCHER_UI.equals(activity.getClass().getName())) {
            return;
        }
        final Activity targetActivity = activity;
        final boolean[] handled = { false };
        Runnable attachTask = () -> {
            if (!popup.isShowing() || targetActivity.isFinishing() || targetActivity.isDestroyed()) {
                return;
            }
            if (tryAttachPlusMenuEntry(popup, contentView, targetActivity, callback)) {
                handled[0] = true;
            }
        };
        try {
            ViewTreeObserver vto = contentView.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        ViewTreeObserver cur = contentView.getViewTreeObserver();
                        if (cur != null && cur.isAlive()) {
                            cur.removeOnPreDrawListener(this);
                        }
                        attachTask.run();
                        return true;
                    }
                });
            }
        } catch (Throwable ignored) {
        }
        contentView.post(() -> {
            if (!handled[0]) {
                attachTask.run();
            }
        });
    }

    private boolean tryAttachPlusMenuEntry(
            PopupWindow popup, View contentView, Activity activity, Callback callback) {
        View searchRoot = contentView;
        if (contentView.getParent() instanceof View
                && PLUS_MENU_WRAPPER_TAG.equals(((View) contentView.getParent()).getTag())) {
            searchRoot = (View) contentView.getParent();
        }
        View existingHeader = searchRoot.findViewWithTag(PLUS_MENU_HEADER_TAG);
        ListView listView = findFirstListView(contentView);

        if (!plusMenuEntryEnabled) {
            if (existingHeader instanceof LinearLayout) {
                ((LinearLayout) existingHeader).removeAllViews();
                existingHeader.setVisibility(View.GONE);
                adjustPlusMenuHeight(popup, contentView, listView, 0);
                return true;
            }
            return false;
        }
        if (!isWeChatPlusMenu(contentView)) {
            return false;
        }

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        int rowHeight = Math.round(50f * density);
        int textColor = 0xFFFFFFFF;
        float textSizePx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, dm);
        int padLeft = Math.round(18f * density);

        View sampleRow = findSamplePlusRow(listView, contentView);
        if (sampleRow != null) {
            int h = sampleRow.getHeight() > 0 ? sampleRow.getHeight() : sampleRow.getMeasuredHeight();
            if (h >= Math.round(40f * density) && h <= Math.round(68f * density)) {
                rowHeight = h;
            }
            int pl = sampleRow.getPaddingLeft();
            if (pl >= Math.round(12f * density) && pl <= Math.round(30f * density)) {
                padLeft = pl;
            }
            TextView tv = findFirstNonEmptyTextView(sampleRow);
            if (tv != null) {
                textColor = tv.getCurrentTextColor();
                float sz = tv.getTextSize();
                if (sz >= Math.round(12f * density) && sz <= Math.round(22f * density)) {
                    textSizePx = sz;
                }
            }
        }

        LinearLayout headerBox = existingHeader instanceof LinearLayout ? (LinearLayout) existingHeader : null;
        if (headerBox == null) {
            headerBox = new LinearLayout(activity);
            headerBox.setOrientation(LinearLayout.VERTICAL);
            headerBox.setTag(PLUS_MENU_HEADER_TAG);

            boolean attached = false;
            if (listView != null && listView.getParent() instanceof ViewGroup) {
                attached = wrapPlusMenuListView(activity, popup, contentView, listView, headerBox, rowHeight);
            }
            if (!attached && listView != null) {
                try {
                    headerBox.setLayoutParams(new AbsListView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    listView.addHeaderView(headerBox, null, false);
                    attached = true;
                } catch (Throwable ignored) {
                }
            }
            if (!attached) {
                return false;
            }
        }

        headerBox.removeAllViews();
        headerBox.setVisibility(View.VISIBLE);
        int iconSize = Math.round(22f * density);
        int iconGap = Math.round(14f * density);
        int dividerH = Math.max(1, Math.round(0.5f * density));

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(rowHeight);
        row.setPadding(padLeft, 0, padLeft, 0);
        row.setBackground(createColorSelector(Color.TRANSPARENT, 0x22FFFFFF));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> {
            try {
                popup.dismiss();
            } catch (Throwable ignored) {
            }
            View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
            if (decor != null) {
                decor.post(() -> showControlPanelDialog(activity, callback));
            } else {
                showControlPanelDialog(activity, callback);
            }
        });

        View icon = new View(activity);
        icon.setBackground(createPlusSparkDrawable(activity, iconSize, textColor));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconSize, iconSize);
        iconLp.rightMargin = iconGap;
        row.addView(icon, iconLp);

        TextView label = new TextView(activity);
        label.setText("微信助手");
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, textSizePx);
        label.setTextColor(textColor);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(label, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        headerBox.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight));

        View div = new View(activity);
        div.setBackgroundColor(0x24FFFFFF);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dividerH);
        divLp.leftMargin = padLeft + iconSize + iconGap;
        headerBox.addView(div, divLp);

        adjustPlusMenuHeight(popup, contentView, listView, rowHeight + dividerH);
        return true;
    }

    private boolean wrapPlusMenuListView(
            Activity activity, PopupWindow popup, View contentView, ListView listView,
            LinearLayout headerBox, int rowHeight) {
        ViewParent vp = listView.getParent();
        if (!(vp instanceof ViewGroup)) {
            return false;
        }
        try {
            ViewGroup origParent = (ViewGroup) vp;
            int idx = origParent.indexOfChild(listView);
            if (idx < 0) {
                return false;
            }
            final ViewGroup.LayoutParams origLp = listView.getLayoutParams();
            final Drawable origBg = listView.getBackground();
            final int origPL = listView.getPaddingLeft();
            final int origPT = listView.getPaddingTop();
            final int origPR = listView.getPaddingRight();
            final int origPB = listView.getPaddingBottom();

            final LinearLayout wrapper = new LinearLayout(activity);
            wrapper.setOrientation(LinearLayout.VERTICAL);
            wrapper.setTag(PLUS_MENU_WRAPPER_TAG);
            if (origBg != null) {
                wrapper.setBackground(origBg);
                wrapper.setPadding(origPL, origPT, origPR, origPB);
                listView.setBackground(null);
                listView.setPadding(0, 0, 0, 0);
            }
            origParent.removeViewAt(idx);
            wrapper.addView(headerBox, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            boolean bounded = popup.getHeight() > 0 || (origLp != null && origLp.height > 0);
            LinearLayout.LayoutParams listLp;
            if (bounded) {
                listLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            } else {
                int targetH = listView.getHeight() > 0 ? listView.getHeight() : listView.getMeasuredHeight();
                if (targetH <= 0 && listView.getAdapter() != null) {
                    targetH = listView.getAdapter().getCount() * rowHeight;
                }
                listLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        targetH > 0 ? targetH : ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            wrapper.addView(listView, listLp);
            if (origLp != null) {
                origParent.addView(wrapper, idx, origLp);
            } else {
                origParent.addView(wrapper, idx, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            if (contentView == listView) {
                wrapper.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) {}
                    @Override public void onViewDetachedFromWindow(View v) {
                        wrapper.removeOnAttachStateChangeListener(this);
                        wrapper.post(() -> {
                            if (wrapper.isAttachedToWindow()) return;
                            try {
                                ViewParent wp = wrapper.getParent();
                                wrapper.removeView(listView);
                                if (origBg != null) {
                                    listView.setBackground(origBg);
                                    listView.setPadding(origPL, origPT, origPR, origPB);
                                }
                                if (wp instanceof ViewGroup) {
                                    ViewGroup wpg = (ViewGroup) wp;
                                    int wIdx = wpg.indexOfChild(wrapper);
                                    wpg.removeView(wrapper);
                                    if (wIdx >= 0) {
                                        if (origLp != null) wpg.addView(listView, wIdx, origLp);
                                        else wpg.addView(listView, wIdx);
                                    }
                                }
                            } catch (Throwable ignored) {}
                        });
                    }
                });
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void adjustPlusMenuHeight(PopupWindow popup, View contentView, ListView listView, int extraH) {
        DisplayMetrics dm = contentView.getResources().getDisplayMetrics();
        int maxH = Math.round(dm.heightPixels * 0.78f);
        if (listView != null) {
            View target = listView;
            if (listView.getParent() instanceof View
                    && PLUS_MENU_WRAPPER_TAG.equals(((View) listView.getParent()).getTag())) {
                target = (View) listView.getParent();
            }
            adjustFixedHeight(target, extraH, maxH);
            if (target.getParent() instanceof View && target.getParent() != contentView) {
                adjustFixedHeight((View) target.getParent(), extraH, maxH);
            }
        }
        int curH = popup.getHeight();
        if (curH > 0) {
            int baseH;
            synchronized (plusPopupBaseHeights) {
                Integer saved = plusPopupBaseHeights.get(popup);
                if (saved == null) {
                    saved = curH;
                    plusPopupBaseHeights.put(popup, saved);
                }
                baseH = saved;
            }
            int want = Math.min(baseH + extraH, maxH);
            if (want != curH && popup.isShowing()) {
                try {
                    popup.update(popup.getWidth() > 0 ? popup.getWidth() : -1, want);
                } catch (Throwable ignored) {}
            }
        } else if (popup.isShowing()) {
            contentView.requestLayout();
        }
    }

    private void adjustFixedHeight(View target, int extraH, int maxH) {
        ViewGroup.LayoutParams lp = target.getLayoutParams();
        if (lp == null || lp.height <= 0) {
            return;
        }
        int baseH;
        synchronized (plusListBaseHeights) {
            Integer saved = plusListBaseHeights.get(target);
            if (saved == null) {
                saved = lp.height;
                plusListBaseHeights.put(target, saved);
            }
            baseH = saved;
        }
        int want = Math.min(baseH + extraH, maxH);
        if (lp.height != want) {
            lp.height = want;
            target.setLayoutParams(lp);
        }
    }

    private static boolean isWeChatPlusMenu(View root) {
        if (root == null) return false;
        Set<String> matched = new HashSet<>();
        ArrayDeque<View> q = new ArrayDeque<>();
        q.add(root);
        int steps = 0;
        ListView foundList = null;
        while (!q.isEmpty() && steps < 220) {
            View v = q.poll();
            steps++;
            if (PLUS_MENU_HEADER_TAG.equals(v.getTag())) continue;
            if (v instanceof ListView && foundList == null) foundList = (ListView) v;
            if (v instanceof TextView && ((TextView) v).getText() != null) {
                String t = ((TextView) v).getText().toString().trim();
                if (PLUS_MENU_KEYWORDS.contains(t)) {
                    matched.add(t);
                    if (matched.size() >= 2) return true;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) q.add(vg.getChildAt(i));
            }
        }
        if (foundList != null && foundList.getChildCount() == 0 && foundList.getAdapter() != null) {
            try {
                ListAdapter adapter = foundList.getAdapter();
                int n = Math.min(adapter.getCount(), 10);
                for (int i = 0; i < n; i++) {
                    View item = adapter.getView(i, null, foundList);
                    TextView tv = findFirstNonEmptyTextView(item);
                    if (tv != null && tv.getText() != null) {
                        String t = tv.getText().toString().trim();
                        if (PLUS_MENU_KEYWORDS.contains(t)) {
                            matched.add(t);
                            if (matched.size() >= 2) return true;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private static ListView findFirstListView(View root) {
        if (root instanceof ListView) return (ListView) root;
        if (!(root instanceof ViewGroup)) return null;
        ArrayDeque<View> q = new ArrayDeque<>();
        q.add(root);
        int steps = 0;
        while (!q.isEmpty() && steps < 120) {
            View v = q.poll();
            steps++;
            if (v instanceof ListView) return (ListView) v;
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) q.add(vg.getChildAt(i));
            }
        }
        return null;
    }

    private static View findSamplePlusRow(ListView listView, View contentView) {
        if (listView != null) {
            for (int i = 0; i < listView.getChildCount(); i++) {
                View c = listView.getChildAt(i);
                if (c != null && !PLUS_MENU_HEADER_TAG.equals(c.getTag())) {
                    return c;
                }
            }
        }
        return null;
    }

    private static TextView findFirstNonEmptyTextView(View root) {
        if (root == null) return null;
        ArrayDeque<View> q = new ArrayDeque<>();
        q.add(root);
        int steps = 0;
        while (!q.isEmpty() && steps < 40) {
            View v = q.poll();
            steps++;
            if (v instanceof TextView && ((TextView) v).getText() != null
                    && !((TextView) v).getText().toString().trim().isEmpty()) {
                return (TextView) v;
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) q.add(vg.getChildAt(i));
            }
        }
        return null;
    }

    private static Activity unwrapActivity(Context ctx) {
        Context cur = ctx;
        int depth = 0;
        while (cur instanceof ContextWrapper && depth < 8) {
            if (cur instanceof Activity) return (Activity) cur;
            cur = ((ContextWrapper) cur).getBaseContext();
            depth++;
        }
        return cur instanceof Activity ? (Activity) cur : null;
    }

    private static Drawable createPlusSparkDrawable(Context context, int sizePx, int color) {
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        float s = sizePx / 24f;
        canvas.scale(s, s);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(color);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(1.8f);
        p.setStrokeJoin(Paint.Join.ROUND);
        Path star = new Path();
        star.moveTo(12f, 3.5f);
        star.lineTo(14.1f, 9.9f);
        star.lineTo(20.5f, 12f);
        star.lineTo(14.1f, 14.1f);
        star.lineTo(12f, 20.5f);
        star.lineTo(9.9f, 14.1f);
        star.lineTo(3.5f, 12f);
        star.lineTo(9.9f, 9.9f);
        star.close();
        canvas.drawPath(star, p);
        BitmapDrawable d = new BitmapDrawable(context.getResources(), bmp);
        d.setBounds(0, 0, sizePx, sizePx);
        return d;
    }

    private boolean hookSettingUiLifecycle(
            XposedModule module,
            ClassLoader classLoader,
            String className,
            String hookId,
            Callback callback) {
        try {
            Class<?> uiClass = Class.forName(className, false, classLoader);
            boolean hooked = false;
            Method onCreate = findMethodWithParamInHierarchy(uiClass, "onCreate", Bundle.class);
            if (onCreate != null && hookedLifecycleMethods.add(onCreate)) {
                XposedInterface.HookHandle createHandle = module.hook(onCreate)
                        .setId(hookId)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object result = chain.proceed();
                            Object self = chain.getThisObject();
                            if (self instanceof Activity) {
                                Activity selfAct = (Activity) self;
                                scheduleSettingsEntryAttachment(module, selfAct, callback);
                                if (selfAct.getWindow() == null) {
                                    Activity top = topResumedActivityRef.get();
                                    if (top != null && top != selfAct) {
                                        scheduleSettingsEntryAttachment(module, top, callback);
                                    }
                                }
                            }
                            return result;
                        });
                handles.add(createHandle);
                hooked = true;
            } else if (onCreate != null) {
                hooked = true;
            }

            Method onResume = findMethodInHierarchy(uiClass, "onResume");
            if (onResume != null && onResume.getDeclaringClass() == uiClass
                    && hookedLifecycleMethods.add(onResume)) {
                try {
                    XposedInterface.HookHandle resumeHandle = module.hook(onResume)
                            .setId(hookId + ".resume")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                Object self = chain.getThisObject();
                                if (self instanceof Activity) {
                                    Activity selfAct = (Activity) self;
                                    scheduleSettingsEntryAttachment(module, selfAct, callback);
                                    if (selfAct.getWindow() == null) {
                                        Activity top = topResumedActivityRef.get();
                                        if (top != null && top != selfAct) {
                                            scheduleSettingsEntryAttachment(module, top, callback);
                                        }
                                    }
                                }
                                return result;
                            });
                    handles.add(resumeHandle);
                    hooked = true;
                } catch (Throwable ignored) {
                }
            } else if (onResume != null && onResume.getDeclaringClass() == uiClass) {
                hooked = true;
            }
            if (hooked) {
                module.log(Log.INFO, TAG, "Hooked settings lifecycle: " + className);
            }
            return hooked;
        } catch (ClassNotFoundException ignored) {
            return false;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook " + className, t);
            return false;
        }
    }

    private static Method findMethodWithParamInHierarchy(
            Class<?> cls, String name, Class<?> paramType) {
        for (Class<?> c = cls; c != null && c != Activity.class && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, paramType);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Activity.class && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private void scheduleSettingsEntryAttachment(
            XposedModule module, Activity activity, Callback callback) {
        if (!mayHostRootSettings(activity) || activity.getWindow() == null) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        if (decor == null) {
            return;
        }
        synchronized (pendingSettingsScans) {
            List<Runnable> prev = pendingSettingsScans.remove(decor);
            if (prev != null) {
                for (Runnable r : prev) {
                    decor.removeCallbacks(r);
                }
            }
            List<Runnable> next = new ArrayList<>(4);
            Runnable r0 = () -> tryAttachSettingsEntry(module, activity, callback, false);
            Runnable r1 = () -> {
                if (decor.findViewWithTag(ENTRY_TAG) == null) {
                    tryAttachSettingsEntry(module, activity, callback, false);
                }
            };
            Runnable r2 = () -> {
                if (!hasHelperEntryInDecor(decor)) {
                    tryAttachSettingsEntry(module, activity, callback, true);
                }
            };
            Runnable r3 = () -> {
                if (!hasHelperEntryInDecor(decor)) {
                    tryAttachSettingsEntry(module, activity, callback, true);
                }
            };
            next.add(r0);
            next.add(r1);
            next.add(r2);
            next.add(r3);
            pendingSettingsScans.put(decor, next);
            decor.post(r0);
            decor.postDelayed(r1, 250L);
            decor.postDelayed(r2, 550L);
            decor.postDelayed(r3, 1000L);
        }
    }

    private static boolean mayHostRootSettings(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        String name = activity.getClass().getName();
        return CLS_MAIN_SETTINGS_UI.equals(name)
                || CLS_LEGACY_SETTINGS_UI.equals(name)
                || name.startsWith("com.tencent.mm.plugin.setting.ui.")
                || name.contains(".vas.")
                || name.toLowerCase(Locale.US).contains("setting");
    }

    private static boolean isConfirmedRootSettingsPage(Activity activity, View root) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        String name = activity.getClass().getName();
        if (CLS_MAIN_SETTINGS_UI.equals(name) || CLS_LEGACY_SETTINGS_UI.equals(name)) {
            return true;
        }
        if (root == null) {
            return false;
        }
        Set<String> matchedTabs = new HashSet<>();
        Set<String> matchedSettings = new HashSet<>();
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int steps = 0;
        while (!queue.isEmpty() && steps < 450) {
            View v = queue.poll();
            steps++;
            if (v instanceof TextView && v.getVisibility() == View.VISIBLE) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null) {
                    String text = cs.toString().trim();
                    if (HOME_TAB_TITLES.contains(text)) {
                        matchedTabs.add(text);
                    }
                    if (ROOT_SETTINGS_KEYWORDS.contains(text)) {
                        matchedSettings.add(text);
                    }
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return matchedTabs.size() < 4 && matchedSettings.size() >= 3;
    }

    private void tryAttachSettingsEntry(
            XposedModule module, Activity activity, Callback callback, boolean allowFallback) {
        if (!mayHostRootSettings(activity)) {
            return;
        }
        View content = activity.findViewById(android.R.id.content);
        if (content == null) {
            String name = activity.getClass().getName();
            if (allowFallback && (CLS_MAIN_SETTINGS_UI.equals(name) || CLS_LEGACY_SETTINGS_UI.equals(name))) {
                attachActionBarFallbackMenu(module, activity, callback);
            }
            return;
        }
        if (!isConfirmedRootSettingsPage(activity, content)) {
            return;
        }

        View existing = content.findViewWithTag(ENTRY_TAG);
        if (existing != null) {
            this.settingsEntryAttached = true;
            clearActionBarFallbackMenu(activity);
            return;
        }

        View entryRow = createSettingsEntryRow(activity, callback);
        entryRow.setTag(ENTRY_TAG);
        boolean inserted = tryInsertEntryIntoSettingsLayout(content, entryRow);
        if (inserted) {
            this.settingsEntryAttached = true;
            clearActionBarFallbackMenu(activity);
            if (module != null) {
                module.log(Log.INFO, TAG, "Inserted settings list entry on " + activity.getClass().getName());
            }
        } else if (allowFallback) {
            attachActionBarFallbackMenu(module, activity, callback);
        }
    }

    private boolean tryInsertEntryIntoSettingsLayout(View content, View entryRow) {
        View listLike = findSettingsListLikeView(content);

        if (listLike instanceof ListView) {
            try {
                entryRow.setLayoutParams(new AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                ((ListView) listLike).addHeaderView(entryRow, null, false);
                this.entryPlaceDiag = "已嵌入ListView(搜索/FunBox下方)";
                return true;
            } catch (Throwable ignored) {
            }
        }

        TextView funBoxTv = findTextViewContaining(content, "FunBox");
        if (funBoxTv != null && insertBelowNonListAnchor(funBoxTv, entryRow, listLike)) {
            this.entryPlaceDiag = "已嵌入搜索/FunBox下方";
            return true;
        }
        TextView searchTv = findExactTextView(content, "搜索");
        if (searchTv != null && insertBelowNonListAnchor(searchTv, entryRow, listLike)) {
            this.entryPlaceDiag = "已嵌入搜索/FunBox下方";
            return true;
        }

        if (listLike != null && isRecyclerView(listLike)) {
            try {
                Method getAdapter = listLike.getClass().getMethod("getAdapter");
                Object adapter = getAdapter.invoke(listLike);
                if (adapter != null) {
                    Method addHeader = findSingleViewArgMethod(adapter.getClass(), "addHeaderView");
                    if (addHeader != null) {
                        addHeader.setAccessible(true);
                        addHeader.invoke(adapter, entryRow);
                        this.entryPlaceDiag = "已嵌入RecyclerViewHeader";
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // Priority 4: Insert directly above listLike in its parent LinearLayout or wrapped FrameLayout
        if (listLike != null && listLike.getParent() instanceof ViewGroup) {
            ViewGroup origParent = (ViewGroup) listLike.getParent();
            if (!isToolbarDescendant(origParent)) {
                int idx = origParent.indexOfChild(listLike);
                if (idx >= 0) {
                    if (origParent instanceof LinearLayout
                            && ((LinearLayout) origParent).getOrientation() == LinearLayout.VERTICAL) {
                        origParent.addView(entryRow, idx, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                        this.entryPlaceDiag = "已嵌入列表上方(LinearLayout)";
                        return true;
                    } else if (origParent instanceof FrameLayout) {
                        ViewGroup.LayoutParams origLp = listLike.getLayoutParams();
                        origParent.removeViewAt(idx);
                        LinearLayout wrapper = new LinearLayout(content.getContext());
                        wrapper.setOrientation(LinearLayout.VERTICAL);
                        wrapper.addView(entryRow, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                        wrapper.addView(listLike, new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
                        if (origLp != null) {
                            origParent.addView(wrapper, idx, origLp);
                        } else {
                            origParent.addView(wrapper, idx, new ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                        }
                        this.entryPlaceDiag = "已嵌入列表上方(Wrapper)";
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean insertBelowNonListAnchor(View anchorTextView, View entryRow, View listLike) {
        View cur = anchorTextView;
        int depth = 0;
        while (cur != null && depth < 8) {
            ViewParent vp = cur.getParent();
            if (!(vp instanceof View)) {
                break;
            }
            View parent = (View) vp;
            String parentName = parent.getClass().getName();
            if (parentName.contains("ActionBar") || parentName.contains("Toolbar")) {
                return false;
            }
            if (isAncestorOrSelf(parent, listLike) || isAncestorOrSelf(listLike, parent)) {
                return false;
            }
            if (parent instanceof LinearLayout
                    && ((LinearLayout) parent).getOrientation() == LinearLayout.VERTICAL
                    && !isToolbarDescendant(parent)) {
                LinearLayout ll = (LinearLayout) parent;
                int idx = ll.indexOfChild(cur);
                if (idx >= 0) {
                    ll.addView(entryRow, idx + 1, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    return true;
                }
            }
            cur = parent;
            depth++;
        }
        return false;
    }

    private static boolean isAncestorOrSelf(View candidate, View target) {
        if (candidate == null || target == null) {
            return false;
        }
        View cur = target;
        while (cur != null) {
            if (cur == candidate) {
                return true;
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        return false;
    }

    private static Method findSingleViewArgMethod(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (name.equals(m.getName())) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (pts.length == 1 && pts[0] == View.class) {
                        return m;
                    }
                }
            }
        }
        return null;
    }

    private static boolean isToolbarDescendant(View view) {
        for (View cur = view; cur != null; ) {
            String name = cur.getClass().getName();
            if (name.contains("ActionBar") || name.contains("Toolbar")) {
                return true;
            }
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        return false;
    }

    private static TextView findTextViewContaining(View root, String keyword) {
        if (root == null || keyword == null) {
            return null;
        }
        String lowerKeyword = keyword.toLowerCase();
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int steps = 0;
        while (!queue.isEmpty() && steps < 400) {
            View v = queue.poll();
            steps++;
            String clsName = v.getClass().getName();
            if (clsName.contains("ActionBar") || clsName.contains("Toolbar")) {
                continue;
            }
            if (v instanceof TextView && v.getVisibility() == View.VISIBLE) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null && cs.toString().toLowerCase().contains(lowerKeyword)) {
                    return (TextView) v;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return null;
    }

    private static TextView findExactTextView(View root, String expected) {
        if (root == null || expected == null) {
            return null;
        }
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int steps = 0;
        while (!queue.isEmpty() && steps < 400) {
            View v = queue.poll();
            steps++;
            String clsName = v.getClass().getName();
            if (clsName.contains("ActionBar") || clsName.contains("Toolbar")) {
                continue;
            }
            if (v instanceof TextView && v.getVisibility() == View.VISIBLE) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null && expected.equals(cs.toString().trim())) {
                    return (TextView) v;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return null;
    }

    private static View findSettingsListLikeView(View root) {
        View byId = root.findViewById(android.R.id.list);
        if (byId != null) {
            return byId;
        }
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int steps = 0;
        while (!queue.isEmpty() && steps < 300) {
            View v = queue.poll();
            steps++;
            if (v instanceof ListView || isRecyclerView(v)) {
                return v;
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return null;
    }

    private static boolean isRecyclerView(View v) {
        for (Class<?> cls = v.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            if (cls.getName().endsWith(".RecyclerView")) {
                return true;
            }
        }
        return false;
    }

    private void attachActionBarFallbackMenu(XposedModule module, Activity activity, Callback callback) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || activity.getWindow() == null) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        if (decor != null && hasHelperEntryInDecor(decor)) {
            this.settingsEntryAttached = true;
            return;
        }
        if (addTextOptionMenu == null || mmActivityClass == null) {
            try {
                ClassLoader cl = activity.getClass().getClassLoader();
                if (cl != null) {
                    Class<?> mmCls = Class.forName(CLS_MM_ACTIVITY, false, cl);
                    this.mmActivityClass = mmCls;
                    this.addTextOptionMenu = mmCls.getMethod(
                            "addTextOptionMenu",
                            int.class,
                            String.class,
                            MenuItem.OnMenuItemClickListener.class);
                    this.removeOptionMenu = mmCls.getMethod("removeOptionMenu", int.class);
                }
            } catch (Throwable ignored) {
            }
        }
        boolean optionMenuInvoked = false;
        if (addTextOptionMenu != null && mmActivityClass != null && mmActivityClass.isInstance(activity)) {
            try {
                clearActionBarFallbackMenu(activity);
                MenuItem.OnMenuItemClickListener listener = item -> {
                    showControlPanelDialog(activity, callback);
                    return true;
                };
                addTextOptionMenu.invoke(activity, MENU_ID, MENU_TITLE, listener);
                this.entryPlaceDiag = "已回退右上角ActionBar";
                this.settingsEntryAttached = true;
                optionMenuInvoked = true;
                if (module != null) {
                    module.log(Log.INFO, TAG, "Added fallback settings ActionBar menu on " + activity.getClass().getName());
                }
            } catch (Throwable t) {
                if (module != null) {
                    module.log(Log.WARN, TAG, "Failed to add fallback settings menu", t);
                }
            }
        }

        if (decor == null) {
            return;
        }
        if (optionMenuInvoked) {
            decor.postDelayed(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed() && !hasHelperEntryInDecor(decor)) {
                    tryInjectTopBarHelperButton(module, activity, decor, callback);
                }
            }, 150L);
        } else {
            tryInjectTopBarHelperButton(module, activity, decor, callback);
        }
    }

    private static boolean hasHelperEntryInDecor(View decor) {
        if (decor == null) {
            return false;
        }
        if (decor.findViewWithTag(ENTRY_TAG) != null || decor.findViewWithTag(ENTRY_TOPBAR_BTN_TAG) != null) {
            return true;
        }
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(decor);
        int steps = 0;
        while (!queue.isEmpty() && steps < 400) {
            View v = queue.poll();
            steps++;
            if (v instanceof TextView && v.getVisibility() == View.VISIBLE) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null && MENU_TITLE.equals(cs.toString().trim())) {
                    return true;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return false;
    }

    private void tryInjectTopBarHelperButton(
            XposedModule module, Activity activity, View decor, Callback callback) {
        if (decor == null || decor.findViewWithTag(ENTRY_TOPBAR_BTN_TAG) != null) {
            return;
        }
        float density = activity.getResources().getDisplayMetrics().density;
        int minH = Math.round(36f * density);
        int maxH = Math.round(110f * density);

        TextView titleTv = findVisibleTitleInTopArea(decor, new String[] { "设置", "設置", "Settings" }, maxH);
        if (titleTv == null) {
            return;
        }
        int titleColor = titleTv.getCurrentTextColor();
        ViewParent cur = titleTv.getParent();
        int depth = 0;
        while (cur instanceof ViewGroup && depth < 4) {
            ViewGroup vg = (ViewGroup) cur;
            int h = vg.getHeight() > 0 ? vg.getHeight() : vg.getMeasuredHeight();
            boolean isSupported = (vg instanceof FrameLayout)
                    || (vg instanceof RelativeLayout)
                    || (vg instanceof LinearLayout
                    && ((LinearLayout) vg).getOrientation() == LinearLayout.HORIZONTAL);
            if (isSupported && h >= minH && h <= maxH) {
                TextView btn = new TextView(activity);
                btn.setTag(ENTRY_TOPBAR_BTN_TAG);
                btn.setText(MENU_TITLE);
                btn.setTextSize(14f);
                btn.setTypeface(Typeface.DEFAULT_BOLD);
                btn.setTextColor(titleColor);
                btn.setSingleLine(true);
                btn.setGravity(Gravity.CENTER);
                int padH = Math.round(12f * density);
                int padV = Math.round(6f * density);
                btn.setPadding(padH, padV, padH, padV);
                btn.setClickable(true);
                btn.setFocusable(true);
                btn.setOnClickListener(v -> showControlPanelDialog(activity, callback));

                if (vg instanceof FrameLayout) {
                    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.END | Gravity.CENTER_VERTICAL);
                    lp.rightMargin = Math.round(6f * density);
                    vg.addView(btn, lp);
                } else if (vg instanceof RelativeLayout) {
                    RelativeLayout.LayoutParams lp = new RelativeLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.addRule(RelativeLayout.ALIGN_PARENT_END);
                    lp.addRule(RelativeLayout.CENTER_VERTICAL);
                    lp.rightMargin = Math.round(6f * density);
                    vg.addView(btn, lp);
                } else {
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    lp.gravity = Gravity.CENTER_VERTICAL;
                    lp.rightMargin = Math.round(6f * density);
                    vg.addView(btn, lp);
                }
                this.entryPlaceDiag = "已注入顶栏按钮(" + activity.getClass().getSimpleName() + ")";
                this.settingsEntryAttached = true;
                if (module != null) {
                    module.log(Log.INFO, TAG, "Injected top-bar helper button on " + activity.getClass().getName());
                }
                return;
            }
            cur = vg.getParent();
            depth++;
        }
    }

    private static TextView findVisibleTitleInTopArea(View root, String[] titles, int maxYpx) {
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int steps = 0;
        int[] loc = new int[2];
        while (!queue.isEmpty() && steps < 350) {
            View v = queue.poll();
            steps++;
            if (v instanceof TextView && v.getVisibility() == View.VISIBLE) {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null) {
                    String t = cs.toString().trim();
                    for (String expected : titles) {
                        if (expected.equals(t)) {
                            v.getLocationInWindow(loc);
                            if (loc[1] <= maxYpx * 2) {
                                return (TextView) v;
                            }
                        }
                    }
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup vg = (ViewGroup) v;
                for (int i = 0; i < vg.getChildCount(); i++) {
                    queue.add(vg.getChildAt(i));
                }
            }
        }
        return null;
    }

    private void clearActionBarFallbackMenu(Activity activity) {
        if (removeOptionMenu != null && activity != null && mmActivityClass != null && mmActivityClass.isInstance(activity)) {
            try {
                removeOptionMenu.invoke(activity, MENU_ID);
            } catch (Throwable ignored) {
            }
        }
    }

    private View createSettingsEntryRow(Activity activity, Callback callback) {
        float density = activity.getResources().getDisplayMetrics().density;
        boolean isNight = isNightMode(activity);

        int bgNormal = isNight ? 0xFF191919 : 0xFFFFFFFF;
        int bgPressed = isNight ? 0xFF262626 : 0xFFF2F2F2;
        int dividerColor = isNight ? 0xFF2C2C2E : 0xFFEAEAEA;
        int titleColor = isNight ? 0xFFEFEFEF : 0xFF191919;
        int subColor = isNight ? 0xFF8E8E93 : 0xFF8C8C8C;
        int arrowColor = isNight ? 0xFF636366 : 0xFFB8B8B8;

        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);

        View topDivider = new View(activity);
        topDivider.setBackgroundColor(dividerColor);
        container.addView(topDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(0.5f * density))));

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Math.round(54f * density));
        int padH = Math.round(16f * density);
        int padV = Math.round(12f * density);
        row.setPadding(padH, padV, padH, padV);
        row.setBackground(createColorSelector(bgNormal, bgPressed));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> showControlPanelDialog(activity, callback));

        View iconView = new View(activity);
        iconView.setBackground(createHelperBadgeDrawable(activity, Math.round(24f * density)));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                Math.round(24f * density), Math.round(24f * density));
        iconLp.rightMargin = Math.round(12f * density);
        row.addView(iconView, iconLp);

        TextView titleTv = new TextView(activity);
        titleTv.setText(MENU_TITLE);
        titleTv.setTextSize(16f);
        titleTv.setTextColor(titleColor);
        titleTv.setSingleLine(true);
        row.addView(titleTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView versionTv = new TextView(activity);
        versionTv.setText(VERSION_LABEL);
        versionTv.setTextSize(13f);
        versionTv.setTextColor(subColor);
        LinearLayout.LayoutParams verLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        verLp.rightMargin = Math.round(6f * density);
        row.addView(versionTv, verLp);

        TextView arrowTv = new TextView(activity);
        arrowTv.setText("›");
        arrowTv.setTextSize(20f);
        arrowTv.setTextColor(arrowColor);
        row.addView(arrowTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        container.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View bottomDivider = new View(activity);
        bottomDivider.setBackgroundColor(dividerColor);
        container.addView(bottomDivider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(0.5f * density))));

        return container;
    }

    private static Drawable createHelperBadgeDrawable(Context context, int sizePx) {
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        float s = sizePx / 24f;
        canvas.scale(s, s);

        Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bgPaint.setColor(0xFF07C160);
        canvas.drawRoundRect(0f, 0f, 24f, 24f, 6f, 6f, bgPaint);

        Paint sparkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        sparkPaint.setColor(Color.WHITE);
        Path star = new Path();
        star.moveTo(12f, 4.5f);
        star.lineTo(13.9f, 10.1f);
        star.lineTo(19.5f, 12f);
        star.lineTo(13.9f, 13.9f);
        star.lineTo(12f, 19.5f);
        star.lineTo(10.1f, 13.9f);
        star.lineTo(4.5f, 12f);
        star.lineTo(10.1f, 10.1f);
        star.close();
        canvas.drawPath(star, sparkPaint);

        BitmapDrawable drawable = new BitmapDrawable(context.getResources(), bmp);
        drawable.setBounds(0, 0, sizePx, sizePx);
        return drawable;
    }

    private void showControlPanelDialog(Activity activity, Callback callback) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isNight = isNightMode(activity);

        int outerBg = isNight ? 0xFF232325 : 0xFFFFFFFF;
        int cardBg = isNight ? 0xFF2D2F34 : 0xFFF7F8FA;
        int cardBorder = isNight ? 0xFF3C3F46 : 0xFFEAECEF;
        int dividerColor = isNight ? 0xFF3B3D44 : 0xFFEBEDF0;
        int titleColor = isNight ? 0xFFF2F2F2 : 0xFF181818;
        int subtitleColor = isNight ? 0xFF8E929B : 0xFF8A8F99;
        int badgeBg = isNight ? 0xFF183626 : 0xFFE8F8EF;
        int badgeText = isNight ? 0xFF36D983 : 0xFF07C160;
        int closeBg = isNight ? 0xFF34353A : 0xFFF2F3F5;
        int closePressed = isNight ? 0xFF42444A : 0xFFE4E6EA;
        int closeText = isNight ? 0xFFB0B3B8 : 0xFF666666;
        int secondaryBg = isNight ? 0xFF313339 : 0xFFF2F3F5;
        int secondaryPressed = isNight ? 0xFF3C3E45 : 0xFFE6E8EC;
        int secondaryText = isNight ? 0xFFE0E2E6 : 0xFF33363B;

        int pad20 = Math.round(20f * density);
        int pad18 = Math.round(18f * density);
        int radius22 = Math.round(22f * density);
        int radius16 = Math.round(16f * density);
        int radius20 = Math.round(20f * density);
        int stroke1 = Math.max(1, Math.round(density));

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);

        LinearLayout outerCard = new LinearLayout(activity);
        outerCard.setOrientation(LinearLayout.VERTICAL);
        outerCard.setPadding(pad20, pad18, pad20, pad20);
        outerCard.setBackground(createRoundRectDrawable(outerBg, radius22));

        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(activity);
        titleTv.setText(MENU_TITLE);
        titleTv.setTextSize(19f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        headerRow.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView badgeTv = new TextView(activity);
        badgeTv.setText(VERSION_LABEL);
        badgeTv.setTextSize(11.5f);
        badgeTv.setTypeface(Typeface.DEFAULT_BOLD);
        badgeTv.setTextColor(badgeText);
        badgeTv.setPadding(Math.round(8f * density), Math.round(3f * density),
                Math.round(8f * density), Math.round(3f * density));
        badgeTv.setBackground(createRoundRectDrawable(badgeBg, Math.round(10f * density)));
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.leftMargin = Math.round(8f * density);
        headerRow.addView(badgeTv, badgeLp);

        View headerSpacer = new View(activity);
        headerRow.addView(headerSpacer, new LinearLayout.LayoutParams(0, 1, 1f));

        int closeSize = Math.round(30f * density);
        TextView closeBtn = new TextView(activity);
        closeBtn.setText("✕");
        closeBtn.setTextSize(14f);
        closeBtn.setTextColor(closeText);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setBackground(createPillSelector(closeBg, closePressed, closeSize / 2f));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        headerRow.addView(closeBtn, new LinearLayout.LayoutParams(closeSize, closeSize));

        outerCard.addView(headerRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subTv = new TextView(activity);
        subTv.setText("点击绿色标签配置详情，开关即时生效");
        subTv.setTextSize(12f);
        subTv.setTextColor(subtitleColor);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Math.round(4f * density);
        subLp.bottomMargin = Math.round(14f * density);
        outerCard.addView(subTv, subLp);

        ScrollView scrollView = new ScrollView(activity);
        scrollView.setVerticalScrollBarEnabled(false);

        LinearLayout featureCard = new LinearLayout(activity);
        featureCard.setOrientation(LinearLayout.VERTICAL);
        featureCard.setBackground(createRoundBorderDrawable(cardBg, cardBorder, stroke1, radius16));

        TextView tipPreviewTv = new TextView(activity);
        featureCard.addView(createCompactConfigSwitchRow(
                activity,
                "微信防撤回",
                "编辑 ›",
                tipPreviewTv,
                callback.getAntiRevokeTipTemplate(),
                callback.isAntiRevokeEnabled(),
                checked -> callback.setAntiRevokeEnabled(activity, checked),
                () -> showAntiRevokeTipDialog(activity, callback, tipPreviewTv)).rowView);
        featureCard.addView(createHairline(activity, dividerColor, density));

        featureCard.addView(createSwitchRow(
                activity,
                "朋友圈动态长截图",
                "长按朋友圈动态拼接高清原图",
                callback.isSnsLongShotEnabled(),
                checked -> callback.setSnsLongShotEnabled(activity, checked)));
        featureCard.addView(createHairline(activity, dividerColor, density));

        featureCard.addView(createSwitchRow(
                activity,
                "朋友圈视频转发",
                "长按视频动态直接转发给好友",
                callback.isSnsVideoForwardEnabled(),
                checked -> callback.setSnsVideoForwardEnabled(activity, checked)));
        featureCard.addView(createHairline(activity, dividerColor, density));

        TextView purifyCountTv = new TextView(activity);
        final SwitchRowHolder[] purifyHolderRef = new SwitchRowHolder[1];
        purifyHolderRef[0] = createCompactConfigSwitchRow(
                activity,
                "聊天菜单净化",
                "配置 ›",
                purifyCountTv,
                "已隐藏 " + callback.getHiddenChatMenuTitles().size() + " 项",
                callback.isChatMenuPurifyEnabled(),
                checked -> callback.setChatMenuPurifyEnabled(activity, checked),
                () -> showPurifyMenuPickerDialog(activity, callback, () -> {
                    purifyHolderRef[0].switchView.setChecked(callback.isChatMenuPurifyEnabled());
                    purifyCountTv.setText("已隐藏 " + callback.getHiddenChatMenuTitles().size() + " 项");
                }));
        featureCard.addView(purifyHolderRef[0].rowView);
        featureCard.addView(createHairline(activity, dividerColor, density));

        featureCard.addView(createSwitchRow(
                activity,
                "语音转发",
                "长按语音支持原生转发好友/群聊",
                callback.isVoiceForwardEnabled(),
                checked -> callback.setVoiceForwardEnabled(activity, checked)));
        featureCard.addView(createHairline(activity, dividerColor, density));

        TextView diceRpsSummaryTv = new TextView(activity);
        final SwitchRowHolder[] diceHolderRef = new SwitchRowHolder[1];
        diceHolderRef[0] = createCompactConfigSwitchRow(
                activity,
                "骰子 / 猜拳自定义",
                "配置 ›",
                diceRpsSummaryTv,
                callback.getDiceRpsCompactSummary(),
                callback.isDiceRpsEnabled(),
                checked -> {
                    callback.setDiceRpsEnabled(activity, checked);
                    diceRpsSummaryTv.setText(callback.getDiceRpsCompactSummary());
                },
                () -> showDiceRpsSettingsDialog(activity, callback, () -> {
                    diceHolderRef[0].switchView.setChecked(callback.isDiceRpsEnabled());
                    diceRpsSummaryTv.setText(callback.getDiceRpsCompactSummary());
                }));
        featureCard.addView(diceHolderRef[0].rowView);
        featureCard.addView(createHairline(activity, dividerColor, density));

        TextView bottomTabSummaryTv = new TextView(activity);
        final SwitchRowHolder[] bottomTabHolderRef = new SwitchRowHolder[1];
        bottomTabHolderRef[0] = createCompactConfigSwitchRow(
                activity,
                "底栏净化",
                "配置 ›",
                bottomTabSummaryTv,
                callback.isBottomTabPurifyEnabled()
                        ? callback.getBottomTabCompactSummary()
                        : "隐藏发现、通讯录或整个底栏",
                callback.isBottomTabPurifyEnabled(),
                checked -> {
                    callback.setBottomTabPurifyConfig(
                            activity,
                            checked,
                            callback.isBottomTabHideDiscover(),
                            callback.isBottomTabHideContacts(),
                            callback.isBottomTabHideAll());
                    bottomTabSummaryTv.setText(callback.isBottomTabPurifyEnabled()
                            ? callback.getBottomTabCompactSummary()
                            : "隐藏发现、通讯录或整个底栏");
                },
                () -> showBottomTabConfigDialog(activity, callback, () -> {
                    bottomTabHolderRef[0].switchView.setChecked(callback.isBottomTabPurifyEnabled());
                    bottomTabSummaryTv.setText(callback.isBottomTabPurifyEnabled()
                            ? callback.getBottomTabCompactSummary()
                            : "隐藏发现、通讯录或整个底栏");
                }));
        featureCard.addView(bottomTabHolderRef[0].rowView);
        featureCard.addView(createHairline(activity, dividerColor, density));

        final SwitchRowHolder[] plusHolderRef = new SwitchRowHolder[1];
        final boolean[] skipPlusConfirm = new boolean[] { false };
        plusHolderRef[0] = createSwitchRowWithRef(
                activity,
                "首页「＋」菜单入口",
                "首页右上角「＋」显示快捷入口",
                callback.isPlusMenuEntryEnabled(),
                checked -> {
                    if (checked || skipPlusConfirm[0] || this.settingsEntryAttached) {
                        callback.setPlusMenuEntryEnabled(activity, checked);
                        return;
                    }
                    showRoundedConfirmDialog(
                            activity,
                            "确认关闭「＋」菜单入口？",
                            "当前尚未在「我 → 设置」页确认入口已挂载。建议先打开一次微信设置页确认能看到「微信助手 Lite」后再关闭，否则可能暂时找不到配置入口。",
                            "仍然关闭",
                            () -> {
                                skipPlusConfirm[0] = true;
                                callback.setPlusMenuEntryEnabled(activity, false);
                                skipPlusConfirm[0] = false;
                            },
                            () -> {
                                skipPlusConfirm[0] = true;
                                plusHolderRef[0].switchView.setChecked(true);
                                skipPlusConfirm[0] = false;
                            });
                });
        featureCard.addView(plusHolderRef[0].rowView);

        scrollView.addView(featureCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scrollLp.weight = 1f;
        outerCard.addView(scrollView, scrollLp);

        LinearLayout footerRow = new LinearLayout(activity);
        footerRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams footerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = Math.round(14f * density);

        int footerBtnH = Math.round(42f * density);
        TextView statusBtn = new TextView(activity);
        statusBtn.setText("运行状态");
        statusBtn.setTextSize(14f);
        statusBtn.setTypeface(Typeface.DEFAULT_BOLD);
        statusBtn.setTextColor(secondaryText);
        statusBtn.setGravity(Gravity.CENTER);
        statusBtn.setClickable(true);
        statusBtn.setFocusable(true);
        statusBtn.setBackground(createPillSelector(secondaryBg, secondaryPressed, radius20));
        statusBtn.setOnClickListener(v -> showDetailedStatusDialog(activity, callback));
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(0, footerBtnH, 1f);
        statusLp.rightMargin = Math.round(10f * density);
        footerRow.addView(statusBtn, statusLp);

        TextView retryBtn = new TextView(activity);
        retryBtn.setText("重新检测 Hook");
        retryBtn.setTextSize(14f);
        retryBtn.setTypeface(Typeface.DEFAULT_BOLD);
        retryBtn.setTextColor(badgeText);
        retryBtn.setGravity(Gravity.CENTER);
        retryBtn.setClickable(true);
        retryBtn.setFocusable(true);
        retryBtn.setBackground(createPillSelector(badgeBg, secondaryPressed, radius20));
        retryBtn.setOnClickListener(v -> {
            Toast.makeText(activity, "正在重新检测 Hook...", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                boolean ok = callback.retryInstall(activity.getApplication());
                activity.runOnUiThread(() -> Toast.makeText(
                        activity,
                        ok ? "重新检测成功：Hook 已挂载" : "部分未命中，请点击「运行状态」查看",
                        Toast.LENGTH_SHORT).show());
            }, "wx-helper-lite-retry").start();
        });
        footerRow.addView(retryBtn, new LinearLayout.LayoutParams(0, footerBtnH, 1f));

        outerCard.addView(footerRow, footerLp);

        dialog.setContentView(outerCard);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int dialogWidth = Math.min(Math.round(dm.widthPixels * 0.90f), Math.round(396f * density));
            window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        dialog.show();
    }

    private interface OnToggleChanged {
        void onChanged(boolean checked);
    }

    private static final class SwitchRowHolder {
        final View rowView;
        final Switch switchView;

        SwitchRowHolder(View rowView, Switch switchView) {
            this.rowView = rowView;
            this.switchView = switchView;
        }
    }

    private static View createSwitchRow(
            Activity activity, String title, String subtitle, boolean initial, OnToggleChanged listener) {
        return createSwitchRowWithRef(activity, title, subtitle, initial, listener).rowView;
    }

    private static SwitchRowHolder createSwitchRowWithRef(
            Activity activity, String title, String subtitle, boolean initial, OnToggleChanged listener) {
        float density = activity.getResources().getDisplayMetrics().density;
        boolean isNight = isNightMode(activity);

        int titleColor = isNight ? 0xFFF0F0F0 : 0xFF1A1A1A;
        int subtitleColor = isNight ? 0xFF8E929B : 0xFF8A8F99;
        int rowPressed = isNight ? 0xFF363840 : 0xFFEDEFF3;

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(
                Math.round(14f * density),
                Math.round(12f * density),
                Math.round(14f * density),
                Math.round(12f * density));
        row.setBackground(createColorSelector(Color.TRANSPARENT, rowPressed));

        LinearLayout textCol = new LinearLayout(activity);
        textCol.setOrientation(LinearLayout.VERTICAL);

        TextView titleTv = new TextView(activity);
        titleTv.setText(title);
        titleTv.setTextSize(15.5f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        textCol.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subTv = new TextView(activity);
        subTv.setText(subtitle);
        subTv.setTextSize(12f);
        subTv.setTextColor(subtitleColor);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Math.round(2f * density);
        textCol.addView(subTv, subLp);

        row.addView(textCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(activity);
        sw.setChecked(initial);
        styleWeChatSwitch(sw, isNight);
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (listener != null) {
                listener.onChanged(isChecked);
            }
        });
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.leftMargin = Math.round(10f * density);
        row.addView(sw, swLp);

        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> sw.toggle());

        return new SwitchRowHolder(row, sw);
    }

    private static SwitchRowHolder createCompactConfigSwitchRow(
            Activity activity,
            String title,
            String actionLabel,
            TextView subtitleTv,
            String initialSubtitle,
            boolean initialChecked,
            OnToggleChanged onToggle,
            Runnable onConfigClick) {
        float density = activity.getResources().getDisplayMetrics().density;
        boolean isNight = isNightMode(activity);

        int titleColor = isNight ? 0xFFF0F0F0 : 0xFF1A1A1A;
        int subtitleColor = isNight ? 0xFF8E929B : 0xFF8A8F99;
        int rowPressed = isNight ? 0xFF363840 : 0xFFEDEFF3;
        int pillBg = isNight ? 0xFF183626 : 0xFFE8F8EF;
        int pillText = isNight ? 0xFF36D983 : 0xFF07C160;

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(
                Math.round(14f * density),
                Math.round(10f * density),
                Math.round(14f * density),
                Math.round(10f * density));

        LinearLayout leftCol = new LinearLayout(activity);
        leftCol.setOrientation(LinearLayout.VERTICAL);
        leftCol.setClickable(true);
        leftCol.setFocusable(true);
        leftCol.setBackground(createPillSelector(Color.TRANSPARENT, rowPressed, Math.round(8f * density)));
        leftCol.setPadding(0, Math.round(2f * density), Math.round(6f * density), Math.round(2f * density));
        leftCol.setOnClickListener(v -> {
            if (onConfigClick != null) {
                onConfigClick.run();
            }
        });

        LinearLayout titleLine = new LinearLayout(activity);
        titleLine.setOrientation(LinearLayout.HORIZONTAL);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(activity);
        titleTv.setText(title);
        titleTv.setTextSize(15f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleLine.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView pillTv = new TextView(activity);
        pillTv.setText(actionLabel);
        pillTv.setTextSize(11.5f);
        pillTv.setSingleLine(true);
        pillTv.setTypeface(Typeface.DEFAULT_BOLD);
        pillTv.setTextColor(pillText);
        pillTv.setPadding(Math.round(7f * density), Math.round(2f * density),
                Math.round(7f * density), Math.round(2f * density));
        pillTv.setBackground(createRoundRectDrawable(pillBg, Math.round(10f * density)));
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.leftMargin = Math.round(7f * density);
        titleLine.addView(pillTv, pillLp);

        leftCol.addView(titleLine, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        subtitleTv.setText(initialSubtitle);
        subtitleTv.setTextSize(12f);
        subtitleTv.setTextColor(subtitleColor);
        subtitleTv.setSingleLine(false);
        subtitleTv.setMaxLines(2);
        subtitleTv.setLineSpacing(0f, 1.15f);
        subtitleTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Math.round(3f * density);
        leftCol.addView(subtitleTv, subLp);

        row.addView(leftCol, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(activity);
        sw.setContentDescription(title);
        sw.setChecked(initialChecked);
        styleWeChatSwitch(sw, isNight);
        sw.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (onToggle != null) {
                onToggle.onChanged(isChecked);
            }
        });
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.leftMargin = Math.round(10f * density);
        row.addView(sw, swLp);

        return new SwitchRowHolder(row, sw);
    }

    private static void showRoundedConfirmDialog(
            Activity activity,
            String title,
            String message,
            String confirmLabel,
            Runnable onConfirm,
            Runnable onCancel) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            if (onCancel != null) {
                onCancel.run();
            }
            return;
        }
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isNight = isNightMode(activity);

        int outerBg = isNight ? 0xFF232325 : 0xFFFFFFFF;
        int cardBg = isNight ? 0xFF2D2F34 : 0xFFF7F8FA;
        int cardBorder = isNight ? 0xFF3C3F46 : 0xFFEAECEF;
        int titleColor = isNight ? 0xFFF2F2F2 : 0xFF181818;
        int textColor = isNight ? 0xFFDADDE3 : 0xFF33363B;
        int secondaryBg = isNight ? 0xFF313339 : 0xFFF2F3F5;
        int secondaryPressed = isNight ? 0xFF3C3E45 : 0xFFE6E8EC;
        int secondaryText = isNight ? 0xFFE0E2E6 : 0xFF33363B;

        int pad20 = Math.round(20f * density);
        int pad18 = Math.round(18f * density);
        int radius22 = Math.round(22f * density);
        int radius16 = Math.round(16f * density);
        int radius20 = Math.round(20f * density);
        int stroke1 = Math.max(1, Math.round(density));

        final boolean[] decided = new boolean[] { false };
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);
        dialog.setOnCancelListener(d -> {
            if (!decided[0] && onCancel != null) {
                decided[0] = true;
                onCancel.run();
            }
        });

        LinearLayout outerCard = new LinearLayout(activity);
        outerCard.setOrientation(LinearLayout.VERTICAL);
        outerCard.setPadding(pad20, pad18, pad20, pad20);
        outerCard.setBackground(createRoundRectDrawable(outerBg, radius22));

        TextView titleTv = new TextView(activity);
        titleTv.setText(title);
        titleTv.setTextSize(18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.bottomMargin = Math.round(12f * density);
        outerCard.addView(titleTv, titleLp);

        TextView msgTv = new TextView(activity);
        msgTv.setText(message);
        msgTv.setTextSize(13.5f);
        msgTv.setTextColor(textColor);
        msgTv.setLineSpacing(Math.round(3f * density), 1f);
        msgTv.setPadding(Math.round(14f * density), Math.round(12f * density),
                Math.round(14f * density), Math.round(12f * density));
        msgTv.setBackground(createRoundBorderDrawable(cardBg, cardBorder, stroke1, radius16));
        outerCard.addView(msgTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = Math.round(14f * density);
        int btnH = Math.round(42f * density);

        TextView cancelBtn = new TextView(activity);
        cancelBtn.setText("保留入口");
        cancelBtn.setTextSize(14f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setTextColor(secondaryText);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setClickable(true);
        cancelBtn.setFocusable(true);
        cancelBtn.setBackground(createPillSelector(secondaryBg, secondaryPressed, radius20));
        cancelBtn.setOnClickListener(v -> {
            decided[0] = true;
            dialog.dismiss();
            if (onCancel != null) {
                onCancel.run();
            }
        });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        cancelLp.rightMargin = Math.round(10f * density);
        btnRow.addView(cancelBtn, cancelLp);

        TextView confirmBtn = new TextView(activity);
        confirmBtn.setText(confirmLabel);
        confirmBtn.setTextSize(14.5f);
        confirmBtn.setTypeface(Typeface.DEFAULT_BOLD);
        confirmBtn.setTextColor(Color.WHITE);
        confirmBtn.setGravity(Gravity.CENTER);
        confirmBtn.setClickable(true);
        confirmBtn.setFocusable(true);
        confirmBtn.setBackground(createPillSelector(0xFFFA5151, 0xFFE04545, radius20));
        confirmBtn.setOnClickListener(v -> {
            decided[0] = true;
            dialog.dismiss();
            if (onConfirm != null) {
                onConfirm.run();
            }
        });
        btnRow.addView(confirmBtn, new LinearLayout.LayoutParams(0, btnH, 1f));
        outerCard.addView(btnRow, btnRowLp);

        dialog.setContentView(outerCard);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int dialogWidth = Math.min(Math.round(dm.widthPixels * 0.88f), Math.round(380f * density));
            window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        dialog.show();
    }

    private static void styleWeChatSwitch(Switch sw, boolean isNight) {
        int[][] states = new int[][] {
                new int[] { android.R.attr.state_checked },
                new int[0]
        };
        int[] trackColors = new int[] {
                0xFF07C160,
                isNight ? 0xFF4A4D55 : 0xFFD5D8DE
        };
        int[] thumbColors = new int[] {
                Color.WHITE,
                isNight ? 0xFFE5E7EB : Color.WHITE
        };
        sw.setTrackTintList(new ColorStateList(states, trackColors));
        sw.setThumbTintList(new ColorStateList(states, thumbColors));
    }

    private void showPurifyMenuPickerDialog(Activity activity, Callback callback, Runnable onSaved) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isNight = isNightMode(activity);

        int outerBg = isNight ? 0xFF232325 : 0xFFFFFFFF;
        int listBg = isNight ? 0xFF2D2F34 : 0xFFF7F8FA;
        int listBorder = isNight ? 0xFF3C3F46 : 0xFFEAECEF;
        int dividerColor = isNight ? 0xFF3B3D44 : 0xFFEBEDF0;
        int titleColor = isNight ? 0xFFF2F2F2 : 0xFF181818;
        int subtitleColor = isNight ? 0xFF8E929B : 0xFF8A8F99;
        int itemTextColor = isNight ? 0xFFEAEAEA : 0xFF222222;
        int secondaryBg = isNight ? 0xFF313339 : 0xFFF2F3F5;
        int secondaryPressed = isNight ? 0xFF3C3E45 : 0xFFE6E8EC;
        int secondaryText = isNight ? 0xFFE0E2E6 : 0xFF33363B;
        int chipBlueBg = isNight ? 0xFF1E2E44 : 0xFFEBF3FF;
        int chipBlueText = isNight ? 0xFF64A8FF : 0xFF1677FF;

        int pad20 = Math.round(20f * density);
        int pad18 = Math.round(18f * density);
        int radius22 = Math.round(22f * density);
        int radius16 = Math.round(16f * density);
        int radius20 = Math.round(20f * density);
        int stroke1 = Math.max(1, Math.round(density));

        List<String> candidates = callback.getPurifyCandidateTitles(activity);
        Set<String> selected = new HashSet<>(callback.getHiddenChatMenuTitles());

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);

        LinearLayout outerCard = new LinearLayout(activity);
        outerCard.setOrientation(LinearLayout.VERTICAL);
        outerCard.setPadding(pad20, pad18, pad20, pad20);
        outerCard.setBackground(createRoundRectDrawable(outerBg, radius22));

        TextView titleTv = new TextView(activity);
        titleTv.setText("净化聊天长按菜单");
        titleTv.setTextSize(18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        outerCard.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subTv = new TextView(activity);
        subTv.setText("勾选不需要的按钮，长按聊天消息时将自动隐藏");
        subTv.setTextSize(12f);
        subTv.setTextColor(subtitleColor);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Math.round(3f * density);
        outerCard.addView(subTv, subLp);

        LinearLayout quickRow = new LinearLayout(activity);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams quickLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        quickLp.topMargin = Math.round(12f * density);
        quickLp.bottomMargin = Math.round(10f * density);

        List<CheckBox> allCheckBoxes = new ArrayList<>();
        List<String> checkBoxTitles = new ArrayList<>();

        TextView recBtn = new TextView(activity);
        recBtn.setText("推荐隐藏");
        recBtn.setTextSize(12.5f);
        recBtn.setTypeface(Typeface.DEFAULT_BOLD);
        recBtn.setTextColor(chipBlueText);
        recBtn.setPadding(Math.round(12f * density), Math.round(6f * density),
                Math.round(12f * density), Math.round(6f * density));
        recBtn.setBackground(createPillSelector(chipBlueBg, secondaryPressed, Math.round(14f * density)));
        recBtn.setClickable(true);
        recBtn.setFocusable(true);
        recBtn.setOnClickListener(v -> {
            selected.clear();
            selected.addAll(ChatMenuPurifyHook.RECOMMENDED_PURIFY_TITLES);
            for (int i = 0; i < allCheckBoxes.size(); i++) {
                allCheckBoxes.get(i).setChecked(selected.contains(checkBoxTitles.get(i)));
            }
        });
        LinearLayout.LayoutParams recLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        recLp.rightMargin = Math.round(8f * density);
        quickRow.addView(recBtn, recLp);

        TextView clearBtn = new TextView(activity);
        clearBtn.setText("全部取消");
        clearBtn.setTextSize(12.5f);
        clearBtn.setTextColor(secondaryText);
        clearBtn.setPadding(Math.round(12f * density), Math.round(6f * density),
                Math.round(12f * density), Math.round(6f * density));
        clearBtn.setBackground(createPillSelector(secondaryBg, secondaryPressed, Math.round(14f * density)));
        clearBtn.setClickable(true);
        clearBtn.setFocusable(true);
        clearBtn.setOnClickListener(v -> {
            selected.clear();
            for (CheckBox cb : allCheckBoxes) {
                cb.setChecked(false);
            }
        });
        quickRow.addView(clearBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        outerCard.addView(quickRow, quickLp);

        ScrollView scrollView = new ScrollView(activity);
        LinearLayout listCard = new LinearLayout(activity);
        listCard.setOrientation(LinearLayout.VERTICAL);
        listCard.setBackground(createRoundBorderDrawable(listBg, listBorder, stroke1, radius16));

        int[][] cbStates = new int[][] {
                new int[] { android.R.attr.state_checked },
                new int[0]
        };
        ColorStateList cbTint = new ColorStateList(cbStates, new int[] {
                0xFF07C160,
                isNight ? 0xFF8E929B : 0xFF9AA0A6
        });

        for (int i = 0; i < candidates.size(); i++) {
            final String title = candidates.get(i);
            if (i > 0) {
                listCard.addView(createHairline(activity, dividerColor, density));
            }
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(Math.round(14f * density), Math.round(8f * density),
                    Math.round(14f * density), Math.round(8f * density));
            row.setBackground(createColorSelector(Color.TRANSPARENT, secondaryPressed));

            TextView labelTv = new TextView(activity);
            labelTv.setText(title);
            labelTv.setTextSize(15f);
            labelTv.setTextColor(itemTextColor);
            labelTv.setEllipsize(TextUtils.TruncateAt.END);
            labelTv.setSingleLine(true);
            row.addView(labelTv, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            CheckBox cb = new CheckBox(activity);
            cb.setButtonTintList(cbTint);
            cb.setChecked(selected.contains(title));
            cb.setOnCheckedChangeListener((buttonView, isChecked) -> {
                if (isChecked) {
                    selected.add(title);
                } else {
                    selected.remove(title);
                }
            });
            allCheckBoxes.add(cb);
            checkBoxTitles.add(title);
            row.addView(cb, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            row.setClickable(true);
            row.setFocusable(true);
            row.setOnClickListener(v -> cb.toggle());

            listCard.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        scrollView.addView(listCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int maxListHeight = Math.round(Math.min(340f * density, dm.heightPixels * 0.44f));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, maxListHeight);
        outerCard.addView(scrollView, scrollLp);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = Math.round(14f * density);

        int btnH = Math.round(42f * density);
        TextView cancelBtn = new TextView(activity);
        cancelBtn.setText("取消");
        cancelBtn.setTextSize(14.5f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setTextColor(secondaryText);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setClickable(true);
        cancelBtn.setFocusable(true);
        cancelBtn.setBackground(createPillSelector(secondaryBg, secondaryPressed, radius20));
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        cancelLp.rightMargin = Math.round(10f * density);
        btnRow.addView(cancelBtn, cancelLp);

        TextView saveBtn = new TextView(activity);
        saveBtn.setText("保存");
        saveBtn.setTextSize(15f);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setClickable(true);
        saveBtn.setFocusable(true);
        saveBtn.setBackground(createPillSelector(0xFF07C160, 0xFF059E4E, radius20));
        saveBtn.setOnClickListener(v -> {
            callback.setHiddenChatMenuTitles(activity, selected);
            if (!selected.isEmpty() && !callback.isChatMenuPurifyEnabled()) {
                callback.setChatMenuPurifyEnabled(activity, true);
            }
            if (onSaved != null) {
                onSaved.run();
            }
            Toast.makeText(
                    activity,
                    "已保存净化配置（隐藏 " + selected.size() + " 项）",
                    Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, btnH, 1.25f));

        outerCard.addView(btnRow, btnRowLp);

        dialog.setContentView(outerCard);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int dialogWidth = Math.min(Math.round(dm.widthPixels * 0.88f), Math.round(380f * density));
            window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        dialog.show();
    }

    private void showAntiRevokeTipDialog(Activity activity, Callback callback, TextView previewTv) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isNight = isNightMode(activity);

        int outerBg = isNight ? 0xFF232325 : 0xFFFFFFFF;
        int cardBg = isNight ? 0xFF2D2F34 : 0xFFF7F8FA;
        int cardBorder = isNight ? 0xFF3C3F46 : 0xFFEAECEF;
        int inputBg = isNight ? 0xFF23252A : 0xFFFFFFFF;
        int inputBorder = isNight ? 0xFF3C3F46 : 0xFFD8DCE3;
        int titleColor = isNight ? 0xFFF2F2F2 : 0xFF181818;
        int subtitleColor = isNight ? 0xFF8E929B : 0xFF8A8F99;
        int closeBg = isNight ? 0xFF34353A : 0xFFF2F3F5;
        int closePressed = isNight ? 0xFF42444A : 0xFFE4E6EA;
        int closeText = isNight ? 0xFFB0B3B8 : 0xFF666666;
        int secondaryBg = isNight ? 0xFF313339 : 0xFFF2F3F5;
        int secondaryPressed = isNight ? 0xFF3C3E45 : 0xFFE6E8EC;
        int secondaryText = isNight ? 0xFFE0E2E6 : 0xFF33363B;
        int accentGreen = isNight ? 0xFF36D983 : 0xFF07C160;
        int accentSoft = isNight ? 0xFF183626 : 0xFFE8F8EF;

        int pad20 = Math.round(20f * density);
        int pad18 = Math.round(18f * density);
        int radius22 = Math.round(22f * density);
        int radius16 = Math.round(16f * density);
        int radius12 = Math.round(12f * density);
        int radius20 = Math.round(20f * density);
        int stroke1 = Math.max(1, Math.round(density));

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);

        LinearLayout outerCard = new LinearLayout(activity);
        outerCard.setOrientation(LinearLayout.VERTICAL);
        outerCard.setPadding(pad20, pad18, pad20, pad20);
        outerCard.setBackground(createRoundRectDrawable(outerBg, radius22));

        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(activity);
        titleTv.setText("防撤回提示文案");
        titleTv.setTextSize(18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        headerRow.addView(titleTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        int closeSize = Math.round(30f * density);
        TextView closeBtn = new TextView(activity);
        closeBtn.setText("✕");
        closeBtn.setTextSize(14f);
        closeBtn.setTextColor(closeText);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setBackground(createPillSelector(closeBg, closePressed, closeSize / 2f));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        headerRow.addView(closeBtn, new LinearLayout.LayoutParams(closeSize, closeSize));
        outerCard.addView(headerRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView hintTv = new TextView(activity);
        hintTv.setText("用 {type} 自动替换为消息类型（如图片、语音、视频、表情、卡片/文件）。");
        hintTv.setTextSize(12f);
        hintTv.setTextColor(subtitleColor);
        hintTv.setPadding(Math.round(12f * density), Math.round(10f * density),
                Math.round(12f * density), Math.round(10f * density));
        hintTv.setBackground(createRoundBorderDrawable(cardBg, cardBorder, stroke1, radius16));
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = Math.round(10f * density);
        hintLp.bottomMargin = Math.round(12f * density);
        outerCard.addView(hintTv, hintLp);

        EditText input = new EditText(activity);
        input.setText(callback.getAntiRevokeTipTemplate());
        input.setSelection(input.getText().length());
        input.setSingleLine(false);
        input.setMinLines(2);
        input.setMaxLines(4);
        input.setTextSize(14.5f);
        input.setTextColor(titleColor);
        input.setHintTextColor(subtitleColor);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setPadding(Math.round(14f * density), Math.round(12f * density),
                Math.round(14f * density), Math.round(12f * density));
        StateListDrawable inputBgState = new StateListDrawable();
        inputBgState.addState(
                new int[] { android.R.attr.state_focused },
                createRoundBorderDrawable(inputBg, accentGreen, stroke1, radius12));
        inputBgState.addState(
                new int[0],
                createRoundBorderDrawable(inputBg, inputBorder, stroke1, radius12));
        input.setBackground(inputBgState);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.bottomMargin = Math.round(10f * density);
        outerCard.addView(input, inputLp);

        LinearLayout chipRow = new LinearLayout(activity);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams chipRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chipRowLp.bottomMargin = Math.round(16f * density);

        String[][] presets = {
                { "+ {type}", null },
                { "默认", AntiRevokeHook.DEFAULT_TIP_TEMPLATE },
                { "简洁", "对方撤回了一条{type}消息" },
                { "俏皮", "抓到一条{type}撤回" }
        };
        float[] chipWeights = { 1.45f, 1.0f, 1.0f, 1.0f };
        int chipH = Math.round(32f * density);
        for (int i = 0; i < presets.length; i++) {
            final String label = presets[i][0];
            final String tpl = presets[i][1];
            TextView chip = new TextView(activity);
            chip.setText(label);
            chip.setTextSize(12f);
            chip.setTypeface(Typeface.DEFAULT_BOLD);
            chip.setSingleLine(true);
            chip.setGravity(Gravity.CENTER);
            chip.setTextColor(i == 0 ? accentGreen : secondaryText);
            chip.setBackground(createPillSelector(
                    i == 0 ? accentSoft : secondaryBg, secondaryPressed, Math.round(10f * density)));
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> {
                if (tpl == null) {
                    int s = Math.max(0, input.getSelectionStart());
                    int e = Math.max(0, input.getSelectionEnd());
                    input.getText().replace(Math.min(s, e), Math.max(s, e), "{type}");
                } else {
                    input.setText(tpl);
                    input.setSelection(tpl.length());
                }
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, chipH, chipWeights[i]);
            if (i < presets.length - 1) {
                clp.rightMargin = Math.round(6f * density);
            }
            chipRow.addView(chip, clp);
        }
        outerCard.addView(chipRow, chipRowLp);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        int btnH = Math.round(42f * density);

        TextView cancelBtn = new TextView(activity);
        cancelBtn.setText("取消");
        cancelBtn.setTextSize(14f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setTextColor(secondaryText);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setClickable(true);
        cancelBtn.setFocusable(true);
        cancelBtn.setBackground(createPillSelector(secondaryBg, secondaryPressed, radius20));
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        cancelLp.rightMargin = Math.round(10f * density);
        btnRow.addView(cancelBtn, cancelLp);

        TextView saveBtn = new TextView(activity);
        saveBtn.setText("保存");
        saveBtn.setTextSize(14.5f);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setClickable(true);
        saveBtn.setFocusable(true);
        saveBtn.setBackground(createPillSelector(0xFF07C160, 0xFF06AD56, radius20));
        saveBtn.setOnClickListener(v -> {
            String val = input.getText().toString().trim();
            callback.setAntiRevokeTipTemplate(activity, val);
            if (previewTv != null) {
                previewTv.setText(callback.getAntiRevokeTipTemplate());
            }
            Toast.makeText(activity, "已保存防撤回提示文案", Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, btnH, 1.2f));
        outerCard.addView(btnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        dialog.setContentView(outerCard);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int dialogWidth = Math.min(Math.round(dm.widthPixels * 0.90f), Math.round(396f * density));
            window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        dialog.show();
    }

    private void showDiceRpsSettingsDialog(Activity activity, Callback callback, Runnable onSaved) {
        if (activity == null || activity.isFinishing()) {
            return;
        }
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isNight = isNightMode(activity);

        int outerBg = isNight ? 0xFF232325 : 0xFFFFFFFF;
        int cardBg = isNight ? 0xFF2D2F34 : 0xFFF7F8FA;
        int cardBorder = isNight ? 0xFF3C3F46 : 0xFFEAECEF;
        int titleColor = isNight ? 0xFFF2F2F2 : 0xFF181818;
        int subtitleColor = isNight ? 0xFF8E929B : 0xFF8A8F99;
        int secondaryBg = isNight ? 0xFF313339 : 0xFFF2F3F5;
        int secondaryPressed = isNight ? 0xFF3C3E45 : 0xFFE6E8EC;
        int secondaryText = isNight ? 0xFFE0E2E6 : 0xFF33363B;
        int activeBg = isNight ? 0xFF183626 : 0xFFE8F8EF;
        int activeBorder = isNight ? 0xFF36D983 : 0xFF07C160;
        int activeText = isNight ? 0xFF36D983 : 0xFF07C160;

        int pad20 = Math.round(20f * density);
        int pad18 = Math.round(18f * density);
        int radius22 = Math.round(22f * density);
        int radius16 = Math.round(16f * density);
        int radius12 = Math.round(12f * density);
        int radius20 = Math.round(20f * density);
        int stroke1 = Math.max(1, Math.round(density));

        final int[] modeHolder = new int[] { callback.getDiceRpsMode() };
        final int[] diceHolder = new int[] { callback.getPresetDice() };
        final int[] rpsHolder = new int[] { callback.getPresetRps() };

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);

        LinearLayout outerCard = new LinearLayout(activity);
        outerCard.setOrientation(LinearLayout.VERTICAL);
        outerCard.setPadding(pad20, pad18, pad20, pad20);
        outerCard.setBackground(createRoundRectDrawable(outerBg, radius22));

        TextView titleTv = new TextView(activity);
        titleTv.setText("骰子 / 猜拳自定义");
        titleTv.setTextSize(18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        outerCard.addView(titleTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subTv = new TextView(activity);
        subTv.setText("推荐「发送时弹窗现选」，点击表情时自由决定结果；也可设为固定预设值直接发出");
        subTv.setTextSize(12f);
        subTv.setTextColor(subtitleColor);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Math.round(4f * density);
        subLp.bottomMargin = Math.round(12f * density);
        outerCard.addView(subTv, subLp);

        LinearLayout contentCard = new LinearLayout(activity);
        contentCard.setOrientation(LinearLayout.VERTICAL);
        contentCard.setPadding(Math.round(14f * density), Math.round(12f * density),
                Math.round(14f * density), Math.round(14f * density));
        contentCard.setBackground(createRoundBorderDrawable(cardBg, cardBorder, stroke1, radius16));

        TextView modeLabel = new TextView(activity);
        modeLabel.setText("生效方式");
        modeLabel.setTextSize(13.5f);
        modeLabel.setTypeface(Typeface.DEFAULT_BOLD);
        modeLabel.setTextColor(titleColor);
        contentCard.addView(modeLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout modeRow = new LinearLayout(activity);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams modeRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        modeRowLp.topMargin = Math.round(8f * density);
        modeRowLp.bottomMargin = Math.round(14f * density);

        final TextView[] modeBtns = new TextView[2];
        String[] modeNames = new String[] { "发送时弹窗现选", "固定预设值" };
        int[] modeVals = new int[] { DiceRpsHook.MODE_DIALOG, DiceRpsHook.MODE_PRESET };
        for (int i = 0; i < 2; i++) {
            TextView btn = new TextView(activity);
            btn.setText(modeNames[i]);
            btn.setTextSize(13f);
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(Math.round(10f * density), Math.round(9f * density),
                    Math.round(10f * density), Math.round(9f * density));
            btn.setClickable(true);
            btn.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i == 0) {
                lp.rightMargin = Math.round(8f * density);
            }
            modeBtns[i] = btn;
            modeRow.addView(btn, lp);
        }
        contentCard.addView(modeRow, modeRowLp);

        TextView diceLabel = new TextView(activity);
        diceLabel.setText("固定预设 · 骰子点数");
        diceLabel.setTextSize(13.5f);
        diceLabel.setTypeface(Typeface.DEFAULT_BOLD);
        diceLabel.setTextColor(titleColor);
        contentCard.addView(diceLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout diceRow = new LinearLayout(activity);
        diceRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams diceRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        diceRowLp.topMargin = Math.round(8f * density);
        diceRowLp.bottomMargin = Math.round(14f * density);

        final TextView[] diceBtns = new TextView[6];
        for (int i = 0; i < 6; i++) {
            TextView btn = new TextView(activity);
            btn.setText((i + 1) + "点");
            btn.setTextSize(12.5f);
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(0, Math.round(8f * density), 0, Math.round(8f * density));
            btn.setClickable(true);
            btn.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < 5) {
                lp.rightMargin = Math.round(5f * density);
            }
            diceBtns[i] = btn;
            diceRow.addView(btn, lp);
        }
        contentCard.addView(diceRow, diceRowLp);

        TextView rpsLabel = new TextView(activity);
        rpsLabel.setText("固定预设 · 猜拳手势");
        rpsLabel.setTextSize(13.5f);
        rpsLabel.setTypeface(Typeface.DEFAULT_BOLD);
        rpsLabel.setTextColor(titleColor);
        contentCard.addView(rpsLabel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout rpsRow = new LinearLayout(activity);
        rpsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rpsRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rpsRowLp.topMargin = Math.round(8f * density);

        final TextView[] rpsBtns = new TextView[3];
        String[] rpsTitles = new String[] { "✌️ 剪刀", "✊ 石头", "🖐️ 布" };
        for (int i = 0; i < 3; i++) {
            TextView btn = new TextView(activity);
            btn.setText(rpsTitles[i]);
            btn.setTextSize(13f);
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setGravity(Gravity.CENTER);
            btn.setPadding(0, Math.round(8f * density), 0, Math.round(8f * density));
            btn.setClickable(true);
            btn.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i < 2) {
                lp.rightMargin = Math.round(8f * density);
            }
            rpsBtns[i] = btn;
            rpsRow.addView(btn, lp);
        }
        contentCard.addView(rpsRow, rpsRowLp);

        Runnable refreshSelection = () -> {
            for (int i = 0; i < 2; i++) {
                boolean selected = modeHolder[0] == modeVals[i];
                modeBtns[i].setTextColor(selected ? activeText : secondaryText);
                modeBtns[i].setBackground(selected
                        ? createRoundBorderDrawable(activeBg, activeBorder, stroke1, radius12)
                        : createRoundRectDrawable(secondaryBg, radius12));
            }
            for (int i = 0; i < 6; i++) {
                boolean selected = diceHolder[0] == i;
                diceBtns[i].setTextColor(selected ? activeText : secondaryText);
                diceBtns[i].setBackground(selected
                        ? createRoundBorderDrawable(activeBg, activeBorder, stroke1, radius12)
                        : createRoundRectDrawable(secondaryBg, radius12));
            }
            for (int i = 0; i < 3; i++) {
                boolean selected = rpsHolder[0] == i;
                rpsBtns[i].setTextColor(selected ? activeText : secondaryText);
                rpsBtns[i].setBackground(selected
                        ? createRoundBorderDrawable(activeBg, activeBorder, stroke1, radius12)
                        : createRoundRectDrawable(secondaryBg, radius12));
            }
        };

        for (int i = 0; i < 2; i++) {
            final int val = modeVals[i];
            modeBtns[i].setOnClickListener(v -> {
                modeHolder[0] = val;
                refreshSelection.run();
            });
        }
        for (int i = 0; i < 6; i++) {
            final int val = i;
            diceBtns[i].setOnClickListener(v -> {
                diceHolder[0] = val;
                refreshSelection.run();
            });
        }
        for (int i = 0; i < 3; i++) {
            final int val = i;
            rpsBtns[i].setOnClickListener(v -> {
                rpsHolder[0] = val;
                refreshSelection.run();
            });
        }
        refreshSelection.run();

        outerCard.addView(contentCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = Math.round(14f * density);

        int btnH = Math.round(42f * density);
        TextView cancelBtn = new TextView(activity);
        cancelBtn.setText("取消");
        cancelBtn.setTextSize(14f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setTextColor(secondaryText);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setClickable(true);
        cancelBtn.setFocusable(true);
        cancelBtn.setBackground(createPillSelector(secondaryBg, secondaryPressed, radius20));
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        cancelLp.rightMargin = Math.round(10f * density);
        btnRow.addView(cancelBtn, cancelLp);

        TextView saveBtn = new TextView(activity);
        saveBtn.setText("保存并启用");
        saveBtn.setTextSize(14.5f);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setClickable(true);
        saveBtn.setFocusable(true);
        saveBtn.setBackground(createPillSelector(0xFF07C160, 0xFF06AD56, radius20));
        saveBtn.setOnClickListener(v -> {
            callback.setDiceRpsMode(activity, modeHolder[0]);
            callback.setPresetDice(activity, diceHolder[0]);
            callback.setPresetRps(activity, rpsHolder[0]);
            if (!callback.isDiceRpsEnabled()) {
                callback.setDiceRpsEnabled(activity, true);
            }
            if (onSaved != null) {
                onSaved.run();
            }
            dialog.dismiss();
            Toast.makeText(activity, "已保存骰子/猜拳配置", Toast.LENGTH_SHORT).show();
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, btnH, 1.2f));
        outerCard.addView(btnRow, btnRowLp);

        dialog.setContentView(outerCard);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int dialogWidth = Math.min(Math.round(dm.widthPixels * 0.90f), Math.round(396f * density));
            window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        dialog.show();
    }

    private void showBottomTabConfigDialog(Activity activity, Callback callback, Runnable onSaved) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isNight = isNightMode(activity);

        int outerBg = isNight ? 0xFF232325 : 0xFFFFFFFF;
        int cardBg = isNight ? 0xFF2D2F34 : 0xFFF7F8FA;
        int cardBorder = isNight ? 0xFF3C3F46 : 0xFFEAECEF;
        int dividerColor = isNight ? 0xFF3B3D44 : 0xFFEBEDF0;
        int titleColor = isNight ? 0xFFF2F2F2 : 0xFF181818;
        int subtitleColor = isNight ? 0xFF8E929B : 0xFF8A8F99;
        int closeBg = isNight ? 0xFF34353A : 0xFFF2F3F5;
        int closePressed = isNight ? 0xFF42444A : 0xFFE4E6EA;
        int closeText = isNight ? 0xFFB0B3B8 : 0xFF666666;
        int secondaryBg = isNight ? 0xFF313339 : 0xFFF2F3F5;
        int secondaryPressed = isNight ? 0xFF3C3E45 : 0xFFE6E8EC;
        int secondaryText = isNight ? 0xFFE0E2E6 : 0xFF33363B;

        int pad20 = Math.round(20f * density);
        int pad18 = Math.round(18f * density);
        int radius22 = Math.round(22f * density);
        int radius16 = Math.round(16f * density);
        int radius20 = Math.round(20f * density);
        int stroke1 = Math.max(1, Math.round(density));

        final boolean[] hideDiscover = { callback.isBottomTabHideDiscover() };
        final boolean[] hideContacts = { callback.isBottomTabHideContacts() };
        final boolean[] hideAll = { callback.isBottomTabHideAll() };

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);

        LinearLayout outerCard = new LinearLayout(activity);
        outerCard.setOrientation(LinearLayout.VERTICAL);
        outerCard.setPadding(pad20, pad18, pad20, pad20);
        outerCard.setBackground(createRoundRectDrawable(outerBg, radius22));

        LinearLayout headerRow = new LinearLayout(activity);
        headerRow.setOrientation(LinearLayout.HORIZONTAL);
        headerRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleTv = new TextView(activity);
        titleTv.setText("底栏净化配置");
        titleTv.setTextSize(18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        headerRow.addView(titleTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        int closeSize = Math.round(30f * density);
        TextView closeBtn = new TextView(activity);
        closeBtn.setText("✕");
        closeBtn.setTextSize(14f);
        closeBtn.setTextColor(closeText);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setClickable(true);
        closeBtn.setFocusable(true);
        closeBtn.setBackground(createPillSelector(closeBg, closePressed, closeSize / 2f));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        headerRow.addView(closeBtn, new LinearLayout.LayoutParams(closeSize, closeSize));
        outerCard.addView(headerRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView subTv = new TextView(activity);
        subTv.setText("不会单独隐藏「微信」和「我」；隐藏后仍支持原生左右滑动切换页面。");
        subTv.setTextSize(12f);
        subTv.setTextColor(subtitleColor);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Math.round(4f * density);
        subLp.bottomMargin = Math.round(12f * density);
        outerCard.addView(subTv, subLp);

        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(createRoundBorderDrawable(cardBg, cardBorder, stroke1, radius16));

        SwitchRowHolder discoverRow = createSwitchRowWithRef(
                activity, "隐藏「发现」", "收起底栏的发现入口", hideDiscover[0],
                checked -> hideDiscover[0] = checked);
        SwitchRowHolder contactsRow = createSwitchRowWithRef(
                activity, "隐藏「通讯录」", "收起底栏的通讯录入口", hideContacts[0],
                checked -> hideContacts[0] = checked);
        SwitchRowHolder allRow = createSwitchRowWithRef(
                activity, "隐藏整个底栏（左右滑动切换）", "完全移除底部标签栏，保留原生滑屏切换", hideAll[0],
                checked -> {
                    hideAll[0] = checked;
                    float alpha = checked ? 0.45f : 1f;
                    discoverRow.rowView.setAlpha(alpha);
                    contactsRow.rowView.setAlpha(alpha);
                    discoverRow.switchView.setEnabled(!checked);
                    contactsRow.switchView.setEnabled(!checked);
                    discoverRow.rowView.setEnabled(!checked);
                    contactsRow.rowView.setEnabled(!checked);
                });
        float initAlpha = hideAll[0] ? 0.45f : 1f;
        discoverRow.rowView.setAlpha(initAlpha);
        contactsRow.rowView.setAlpha(initAlpha);
        discoverRow.switchView.setEnabled(!hideAll[0]);
        contactsRow.switchView.setEnabled(!hideAll[0]);
        discoverRow.rowView.setEnabled(!hideAll[0]);
        contactsRow.rowView.setEnabled(!hideAll[0]);

        card.addView(discoverRow.rowView);
        card.addView(createHairline(activity, dividerColor, density));
        card.addView(contactsRow.rowView);
        card.addView(createHairline(activity, dividerColor, density));
        card.addView(allRow.rowView);
        outerCard.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = Math.round(14f * density);
        int btnH = Math.round(42f * density);

        TextView cancelBtn = new TextView(activity);
        cancelBtn.setText("取消");
        cancelBtn.setTextSize(14f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setTextColor(secondaryText);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setClickable(true);
        cancelBtn.setFocusable(true);
        cancelBtn.setBackground(createPillSelector(secondaryBg, secondaryPressed, radius20));
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        cancelLp.rightMargin = Math.round(10f * density);
        btnRow.addView(cancelBtn, cancelLp);

        TextView saveBtn = new TextView(activity);
        saveBtn.setText("保存并启用");
        saveBtn.setTextSize(14.5f);
        saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        saveBtn.setTextColor(Color.WHITE);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setClickable(true);
        saveBtn.setFocusable(true);
        saveBtn.setBackground(createPillSelector(0xFF07C160, 0xFF06AD56, radius20));
        saveBtn.setOnClickListener(v -> {
            callback.setBottomTabPurifyConfig(activity, true, hideDiscover[0], hideContacts[0], hideAll[0]);
            if (onSaved != null) {
                onSaved.run();
            }
            dialog.dismiss();
            Toast.makeText(activity, "已保存底栏净化设置，返回首页生效", Toast.LENGTH_SHORT).show();
        });
        btnRow.addView(saveBtn, new LinearLayout.LayoutParams(0, btnH, 1.2f));
        outerCard.addView(btnRow, btnRowLp);

        dialog.setContentView(outerCard);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int dialogWidth = Math.min(Math.round(dm.widthPixels * 0.90f), Math.round(396f * density));
            window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        dialog.show();
    }

    static void showRoundedChoiceDialog(
            Activity activity,
            String title,
            String[] items,
            String neutralLabel,
            Runnable onNeutral,
            IntConsumer onSelected) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || items == null) {
            return;
        }
        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isNight = isNightMode(activity);

        int outerBg = isNight ? 0xFF232325 : 0xFFFFFFFF;
        int cardBg = isNight ? 0xFF2D2F34 : 0xFFF7F8FA;
        int cardBorder = isNight ? 0xFF3C3F46 : 0xFFEAECEF;
        int dividerColor = isNight ? 0xFF3B3D44 : 0xFFEBEDF0;
        int titleColor = isNight ? 0xFFF2F2F2 : 0xFF181818;
        int rowPressed = isNight ? 0xFF363840 : 0xFFEDEFF3;
        int secondaryBg = isNight ? 0xFF313339 : 0xFFF2F3F5;
        int secondaryPressed = isNight ? 0xFF3C3E45 : 0xFFE6E8EC;
        int secondaryText = isNight ? 0xFFE0E2E6 : 0xFF33363B;
        int accentBg = isNight ? 0xFF183626 : 0xFFE8F8EF;
        int accentText = isNight ? 0xFF36D983 : 0xFF07C160;

        int pad20 = Math.round(20f * density);
        int pad18 = Math.round(18f * density);
        int radius22 = Math.round(22f * density);
        int radius16 = Math.round(16f * density);
        int radius20 = Math.round(20f * density);
        int stroke1 = Math.max(1, Math.round(density));

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);

        LinearLayout outerCard = new LinearLayout(activity);
        outerCard.setOrientation(LinearLayout.VERTICAL);
        outerCard.setPadding(pad20, pad18, pad20, pad20);
        outerCard.setBackground(createRoundRectDrawable(outerBg, radius22));

        TextView titleTv = new TextView(activity);
        titleTv.setText(title);
        titleTv.setTextSize(18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.bottomMargin = Math.round(12f * density);
        outerCard.addView(titleTv, titleLp);

        LinearLayout listCard = new LinearLayout(activity);
        listCard.setOrientation(LinearLayout.VERTICAL);
        listCard.setBackground(createRoundBorderDrawable(cardBg, cardBorder, stroke1, radius16));
        for (int i = 0; i < items.length; i++) {
            if (i > 0) {
                listCard.addView(createHairline(activity, dividerColor, density));
            }
            final int idx = i;
            TextView itemTv = new TextView(activity);
            itemTv.setText(items[i]);
            itemTv.setTextSize(15.5f);
            itemTv.setTextColor(titleColor);
            itemTv.setGravity(Gravity.CENTER_VERTICAL);
            itemTv.setPadding(Math.round(16f * density), Math.round(13f * density),
                    Math.round(16f * density), Math.round(13f * density));
            itemTv.setBackground(createColorSelector(Color.TRANSPARENT, rowPressed));
            itemTv.setClickable(true);
            itemTv.setFocusable(true);
            itemTv.setOnClickListener(v -> {
                dialog.dismiss();
                if (onSelected != null) {
                    onSelected.accept(idx);
                }
            });
            listCard.addView(itemTv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        outerCard.addView(listCard, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = Math.round(14f * density);
        int btnH = Math.round(42f * density);

        if (neutralLabel != null && onNeutral != null) {
            TextView neutralBtn = new TextView(activity);
            neutralBtn.setText(neutralLabel);
            neutralBtn.setTextSize(14f);
            neutralBtn.setTypeface(Typeface.DEFAULT_BOLD);
            neutralBtn.setTextColor(accentText);
            neutralBtn.setGravity(Gravity.CENTER);
            neutralBtn.setClickable(true);
            neutralBtn.setFocusable(true);
            neutralBtn.setBackground(createPillSelector(accentBg, secondaryPressed, radius20));
            neutralBtn.setOnClickListener(v -> {
                dialog.dismiss();
                onNeutral.run();
            });
            LinearLayout.LayoutParams nLp = new LinearLayout.LayoutParams(0, btnH, 1f);
            nLp.rightMargin = Math.round(10f * density);
            btnRow.addView(neutralBtn, nLp);
        }

        TextView cancelBtn = new TextView(activity);
        cancelBtn.setText("取消");
        cancelBtn.setTextSize(14f);
        cancelBtn.setTypeface(Typeface.DEFAULT_BOLD);
        cancelBtn.setTextColor(secondaryText);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setClickable(true);
        cancelBtn.setFocusable(true);
        cancelBtn.setBackground(createPillSelector(secondaryBg, secondaryPressed, radius20));
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        btnRow.addView(cancelBtn, new LinearLayout.LayoutParams(0, btnH, 1f));
        outerCard.addView(btnRow, btnRowLp);

        dialog.setContentView(outerCard);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int dialogWidth = Math.min(Math.round(dm.widthPixels * 0.86f), Math.round(360f * density));
            window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        dialog.show();
    }

    private void showDetailedStatusDialog(Activity activity, Callback callback) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        String lastPageHint = (entryPlaceDiag.startsWith("待打开设置页") || "未挂载".equals(entryPlaceDiag))
                && !TextUtils.isEmpty(lastObservedActivitySimpleName)
                ? ", 最近页:" + lastObservedActivitySimpleName
                : "";
        final String entryDiagLine = entryPlaceDiag + lastPageHint
                + "（+号菜单：" + (plusMenuHooked ? "已挂" : "未挂") + "）";
        final String message = "模块版本：" + VERSION_LABEL + " (libxposed API 102)\n"
                + "设置入口：" + entryDiagLine + "\n"
                + "当前进程：" + callback.getProcessName() + "\n"
                + "微信版本：" + callback.getWeChatVersionDesc() + "\n"
                + "DexKit 缓存：" + callback.getDexCacheDiag() + "\n\n"
                + callback.getStatusSummary();

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        float density = dm.density;
        boolean isNight = isNightMode(activity);

        int outerBg = isNight ? 0xFF232325 : 0xFFFFFFFF;
        int cardBg = isNight ? 0xFF2D2F34 : 0xFFF7F8FA;
        int cardBorder = isNight ? 0xFF3C3F46 : 0xFFEAECEF;
        int titleColor = isNight ? 0xFFF2F2F2 : 0xFF181818;
        int textColor = isNight ? 0xFFE4E6EA : 0xFF22252A;
        int accentBg = isNight ? 0xFF183626 : 0xFFE8F8EF;
        int accentText = isNight ? 0xFF36D983 : 0xFF07C160;
        int secondaryPressed = isNight ? 0xFF3C3E45 : 0xFFE6E8EC;

        int pad20 = Math.round(20f * density);
        int pad18 = Math.round(18f * density);
        int radius22 = Math.round(22f * density);
        int radius16 = Math.round(16f * density);
        int radius20 = Math.round(20f * density);
        int stroke1 = Math.max(1, Math.round(density));

        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setCancelable(true);

        LinearLayout outerCard = new LinearLayout(activity);
        outerCard.setOrientation(LinearLayout.VERTICAL);
        outerCard.setPadding(pad20, pad18, pad20, pad20);
        outerCard.setBackground(createRoundRectDrawable(outerBg, radius22));

        TextView titleTv = new TextView(activity);
        titleTv.setText("运行状态详情");
        titleTv.setTextSize(18f);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setTextColor(titleColor);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.bottomMargin = Math.round(12f * density);
        outerCard.addView(titleTv, titleLp);

        ScrollView scroll = new ScrollView(activity);
        scroll.setVerticalScrollBarEnabled(false);
        TextView msgTv = new TextView(activity);
        msgTv.setText(message);
        msgTv.setTextSize(13f);
        msgTv.setTextColor(textColor);
        msgTv.setLineSpacing(Math.round(3f * density), 1f);
        msgTv.setTextIsSelectable(true);
        msgTv.setPadding(Math.round(14f * density), Math.round(12f * density),
                Math.round(14f * density), Math.round(12f * density));
        msgTv.setBackground(createRoundBorderDrawable(cardBg, cardBorder, stroke1, radius16));
        scroll.addView(msgTv, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(Math.min(dm.heightPixels * 0.50f, 360f * density)));
        outerCard.addView(scroll, scrollLp);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = Math.round(14f * density);
        int btnH = Math.round(42f * density);

        TextView copyBtn = new TextView(activity);
        copyBtn.setText("复制脱敏诊断");
        copyBtn.setTextSize(14f);
        copyBtn.setTypeface(Typeface.DEFAULT_BOLD);
        copyBtn.setTextColor(accentText);
        copyBtn.setGravity(Gravity.CENTER);
        copyBtn.setClickable(true);
        copyBtn.setFocusable(true);
        copyBtn.setBackground(createPillSelector(accentBg, secondaryPressed, radius20));
        copyBtn.setOnClickListener(v -> {
            try {
                ClipboardManager cm =
                        (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    String sanitized = "设置入口：" + entryDiagLine + "\n"
                            + callback.getSanitizedDiagSummary();
                    cm.setPrimaryClip(ClipData.newPlainText("WxHelperLiteDiag", sanitized));
                    Toast.makeText(activity, "已复制脱敏诊断信息到剪贴板", Toast.LENGTH_SHORT).show();
                }
            } catch (Throwable ignored) {
            }
            dialog.dismiss();
        });
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(0, btnH, 1f);
        copyLp.rightMargin = Math.round(10f * density);
        btnRow.addView(copyBtn, copyLp);

        TextView okBtn = new TextView(activity);
        okBtn.setText("确定");
        okBtn.setTextSize(14.5f);
        okBtn.setTypeface(Typeface.DEFAULT_BOLD);
        okBtn.setTextColor(Color.WHITE);
        okBtn.setGravity(Gravity.CENTER);
        okBtn.setClickable(true);
        okBtn.setFocusable(true);
        okBtn.setBackground(createPillSelector(0xFF07C160, 0xFF06AD56, radius20));
        okBtn.setOnClickListener(v -> dialog.dismiss());
        btnRow.addView(okBtn, new LinearLayout.LayoutParams(0, btnH, 1f));
        outerCard.addView(btnRow, btnRowLp);

        dialog.setContentView(outerCard);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int dialogWidth = Math.min(Math.round(dm.widthPixels * 0.90f), Math.round(396f * density));
            window.setLayout(dialogWidth, ViewGroup.LayoutParams.WRAP_CONTENT);
            window.setGravity(Gravity.CENTER);
        }
        dialog.show();
    }

    private static View createHairline(Context context, int color, float density) {
        View v = new View(context);
        v.setBackgroundColor(color);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(0.5f * density))));
        return v;
    }

    private static boolean isNightMode(Context context) {
        return (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    }

    private static Drawable createRoundRectDrawable(int color, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radiusPx);
        d.setColor(color);
        return d;
    }

    private static Drawable createRoundBorderDrawable(int color, int borderColor, int strokePx, float radiusPx) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setCornerRadius(radiusPx);
        d.setColor(color);
        if (strokePx > 0) {
            d.setStroke(strokePx, borderColor);
        }
        return d;
    }

    private static Drawable createPillSelector(int normalColor, int pressedColor, float radiusPx) {
        StateListDrawable selector = new StateListDrawable();
        selector.addState(
                new int[] { android.R.attr.state_pressed },
                createRoundRectDrawable(pressedColor, radiusPx));
        selector.addState(
                new int[0],
                createRoundRectDrawable(normalColor, radiusPx));
        return selector;
    }

    private static Drawable createColorSelector(int normalColor, int pressedColor) {
        StateListDrawable selector = new StateListDrawable();
        selector.addState(
                new int[] { android.R.attr.state_pressed },
                new ColorDrawable(pressedColor));
        selector.addState(
                new int[0],
                new ColorDrawable(normalColor));
        return selector;
    }

    boolean isInstalled() {
        return installed;
    }

    synchronized void uninstall() {
        installed = false;
        weChatClassesHooked = false;
        settingsEntryAttached = false;
        plusMenuHooked = false;
        hookedLifecycleMethods.clear();
        topResumedActivityRef = new WeakReference<>(null);
        Application app = this.registeredApp;
        Application.ActivityLifecycleCallbacks cb = this.settingsLifecycleCallbacks;
        this.registeredApp = null;
        this.settingsLifecycleCallbacks = null;
        if (app != null && cb != null) {
            try {
                app.unregisterActivityLifecycleCallbacks(cb);
            } catch (Throwable ignored) {
            }
        }
        synchronized (pendingSettingsScans) {
            for (Map.Entry<View, List<Runnable>> entry : pendingSettingsScans.entrySet()) {
                View decor = entry.getKey();
                List<Runnable> runnables = entry.getValue();
                if (decor != null && runnables != null) {
                    for (Runnable r : runnables) {
                        decor.removeCallbacks(r);
                    }
                }
            }
            pendingSettingsScans.clear();
        }
        for (XposedInterface.HookHandle handle : handles) {
            try {
                handle.unhook();
            } catch (Throwable ignored) {
            }
        }
        handles.clear();
        mmActivityClass = null;
        addTextOptionMenu = null;
        removeOptionMenu = null;
    }
}
