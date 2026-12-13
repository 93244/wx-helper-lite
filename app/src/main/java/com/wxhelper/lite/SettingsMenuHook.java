package com.wxhelper.lite;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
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
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;
import android.widget.AbsListView;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
        boolean retryInstall(Application app);
    }

    private static final String TAG = "WxHelperLite";
    private static final int MENU_ID = 0x574C01;
    private static final String MENU_TITLE = "微信助手 Lite";
    private static final String VERSION_LABEL = "v1.1.0";
    private static final String ENTRY_TAG = "wx_helper_lite_settings_entry";

    private static final String CLS_BASE_SETTING_PREF_UI =
            "com.tencent.mm.plugin.setting.ui.setting_new.base.BaseSettingPrefUI";
    private static final String CLS_MAIN_SETTINGS_UI =
            "com.tencent.mm.plugin.setting.ui.setting_new.MainSettingsUI";
    private static final String CLS_LEGACY_SETTINGS_UI =
            "com.tencent.mm.plugin.setting.ui.setting.SettingsUI";
    private static final String CLS_MM_ACTIVITY = "com.tencent.mm.ui.MMActivity";

    private final List<XposedInterface.HookHandle> handles = new ArrayList<>();
    private volatile Method addTextOptionMenu;
    private volatile Method removeOptionMenu;
    private volatile String entryPlaceDiag = "未挂载";
    private volatile boolean installed;

    synchronized boolean install(XposedModule module, ClassLoader classLoader, Callback callback) {
        if (installed || classLoader == null) {
            return installed;
        }
        try {
            Class<?> mmActivityClass = Class.forName(CLS_MM_ACTIVITY, false, classLoader);
            this.addTextOptionMenu = mmActivityClass.getMethod(
                    "addTextOptionMenu",
                    int.class,
                    String.class,
                    MenuItem.OnMenuItemClickListener.class);
            this.removeOptionMenu = mmActivityClass.getMethod("removeOptionMenu", int.class);

            boolean hookedAny = false;
            hookedAny |= hookSettingUiLifecycle(
                    module, classLoader, CLS_BASE_SETTING_PREF_UI,
                    "wx-helper-lite.settings-menu.new", callback);
            hookedAny |= hookSettingUiLifecycle(
                    module, classLoader, CLS_LEGACY_SETTINGS_UI,
                    "wx-helper-lite.settings-menu.legacy", callback);

            this.installed = hookedAny;
            if (hookedAny) {
                module.log(Log.INFO, TAG, "Settings menu hook installed");
            } else {
                module.log(Log.WARN, TAG, "No settings UI class found for menu hook");
            }
            return hookedAny;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to install settings menu hook", t);
            return false;
        }
    }

    private boolean hookSettingUiLifecycle(
            XposedModule module,
            ClassLoader classLoader,
            String className,
            String hookId,
            Callback callback) {
        try {
            Class<?> uiClass = Class.forName(className, false, classLoader);
            Method onCreate = uiClass.getDeclaredMethod("onCreate", Bundle.class);
            XposedInterface.HookHandle createHandle = module.hook(onCreate)
                    .setId(hookId)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self instanceof Activity) {
                            scheduleSettingsEntryAttachment(module, (Activity) self, callback);
                        }
                        return result;
                    });
            handles.add(createHandle);

            Method onResume = findMethodInHierarchy(uiClass, "onResume");
            if (onResume != null && onResume.getDeclaringClass() != Activity.class) {
                try {
                    XposedInterface.HookHandle resumeHandle = module.hook(onResume)
                            .setId(hookId + ".resume")
                            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object result = chain.proceed();
                                Object self = chain.getThisObject();
                                if (self instanceof Activity) {
                                    scheduleSettingsEntryAttachment(module, (Activity) self, callback);
                                }
                                return result;
                            });
                    handles.add(resumeHandle);
                } catch (Throwable ignored) {
                }
            }
            module.log(Log.INFO, TAG, "Hooked settings lifecycle: " + className);
            return true;
        } catch (ClassNotFoundException ignored) {
            return false;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook " + className, t);
            return false;
        }
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private void scheduleSettingsEntryAttachment(
            XposedModule module, Activity activity, Callback callback) {
        if (!isTargetSettingsActivity(activity) || activity.getWindow() == null) {
            return;
        }
        View decor = activity.getWindow().getDecorView();
        decor.post(() -> tryAttachSettingsEntry(module, activity, callback, true));
        decor.postDelayed(() -> {
            View content = activity.findViewById(android.R.id.content);
            if (content != null && content.findViewWithTag(ENTRY_TAG) == null) {
                tryAttachSettingsEntry(module, activity, callback, true);
            }
        }, 200L);
    }

    private static boolean isTargetSettingsActivity(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return false;
        }
        String name = activity.getClass().getName();
        return CLS_MAIN_SETTINGS_UI.equals(name) || CLS_LEGACY_SETTINGS_UI.equals(name);
    }

    private void tryAttachSettingsEntry(
            XposedModule module, Activity activity, Callback callback, boolean allowFallback) {
        if (!isTargetSettingsActivity(activity)) {
            return;
        }
        View content = activity.findViewById(android.R.id.content);
        if (content == null) {
            if (allowFallback) {
                attachActionBarFallbackMenu(module, activity, callback);
            }
            return;
        }

        View existing = content.findViewWithTag(ENTRY_TAG);
        if (existing != null) {
            clearActionBarFallbackMenu(activity);
            return;
        }

        View entryRow = createSettingsEntryRow(activity, callback);
        entryRow.setTag(ENTRY_TAG);
        boolean inserted = tryInsertEntryIntoSettingsLayout(content, entryRow);
        if (inserted) {
            clearActionBarFallbackMenu(activity);
            module.log(Log.INFO, TAG, "Inserted settings list entry on " + activity.getClass().getName());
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
            if (isAncestorOrSelf(parent, listLike)) {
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
        if (addTextOptionMenu == null) {
            return;
        }
        try {
            clearActionBarFallbackMenu(activity);
            MenuItem.OnMenuItemClickListener listener = item -> {
                showControlPanelDialog(activity, callback);
                return true;
            };
            addTextOptionMenu.invoke(activity, MENU_ID, MENU_TITLE, listener);
            this.entryPlaceDiag = "已回退右上角ActionBar";
            module.log(Log.INFO, TAG, "Added fallback settings ActionBar menu on " + activity.getClass().getName());
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to add fallback settings menu", t);
        }
    }

    private void clearActionBarFallbackMenu(Activity activity) {
        if (removeOptionMenu != null && activity != null) {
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
        subTv.setText("独立控制各项功能开关，点击「运行状态」可查看详情");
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

        featureCard.addView(createSwitchRow(
                activity,
                "微信防撤回",
                "拦截对方撤回并写入本地灰字提示",
                callback.isAntiRevokeEnabled(),
                checked -> callback.setAntiRevokeEnabled(activity, checked)));
        featureCard.addView(createHairline(activity, dividerColor, density));

        TextView tipPreviewTv = new TextView(activity);
        tipPreviewTv.setMaxWidth(Math.round(135f * density));
        tipPreviewTv.setSingleLine(true);
        tipPreviewTv.setEllipsize(TextUtils.TruncateAt.END);
        View tipSubRow = createConfigSubRow(
                activity,
                "防撤回提示文案",
                tipPreviewTv,
                callback.getAntiRevokeTipTemplate(),
                "编辑 ›",
                () -> showAntiRevokeTipDialog(activity, callback, tipPreviewTv));
        featureCard.addView(tipSubRow);
        featureCard.addView(createHairline(activity, dividerColor, density));

        featureCard.addView(createSwitchRow(
                activity,
                "朋友圈动态长截图",
                "长按带图或图文视频朋友圈拼接原图",
                callback.isSnsLongShotEnabled(),
                checked -> callback.setSnsLongShotEnabled(activity, checked)));
        featureCard.addView(createHairline(activity, dividerColor, density));

        featureCard.addView(createSwitchRow(
                activity,
                "朋友圈视频转发",
                "长按视频朋友圈直接转发给好友",
                callback.isSnsVideoForwardEnabled(),
                checked -> callback.setSnsVideoForwardEnabled(activity, checked)));
        featureCard.addView(createHairline(activity, dividerColor, density));

        SwitchRowHolder purifyHolder = createSwitchRowWithRef(
                activity,
                "聊天菜单净化",
                "隐藏聊天长按菜单中不常用的按钮",
                callback.isChatMenuPurifyEnabled(),
                checked -> callback.setChatMenuPurifyEnabled(activity, checked));
        featureCard.addView(purifyHolder.rowView);
        featureCard.addView(createHairline(activity, dividerColor, density));

        TextView purifyCountTv = new TextView(activity);
        int hiddenCount = callback.getHiddenChatMenuTitles().size();
        View configRow = createConfigSubRow(
                activity,
                "选择要隐藏的菜单项",
                purifyCountTv,
                "已隐藏 " + hiddenCount + " 项",
                "配置 ›",
                () -> showPurifyMenuPickerDialog(activity, callback, () -> {
                    purifyHolder.switchView.setChecked(callback.isChatMenuPurifyEnabled());
                    purifyCountTv.setText("已隐藏 " + callback.getHiddenChatMenuTitles().size() + " 项");
                }));
        featureCard.addView(configRow);
        featureCard.addView(createHairline(activity, dividerColor, density));

        featureCard.addView(createSwitchRow(
                activity,
                "语音转发",
                "长按语音消息新增「转发语音」，支持原生发给好友/群聊",
                callback.isVoiceForwardEnabled(),
                checked -> callback.setVoiceForwardEnabled(activity, checked)));
        featureCard.addView(createHairline(activity, dividerColor, density));

        TextView diceRpsSummaryTv = new TextView(activity);
        diceRpsSummaryTv.setMaxWidth(Math.round(145f * density));
        diceRpsSummaryTv.setSingleLine(true);
        diceRpsSummaryTv.setEllipsize(TextUtils.TruncateAt.END);

        SwitchRowHolder diceRpsHolder = createSwitchRowWithRef(
                activity,
                "骰子 / 猜拳自定义",
                "支持发送时弹窗现选或固定预设点数/手势",
                callback.isDiceRpsEnabled(),
                checked -> {
                    callback.setDiceRpsEnabled(activity, checked);
                    diceRpsSummaryTv.setText(callback.getDiceRpsCompactSummary());
                });
        featureCard.addView(diceRpsHolder.rowView);
        featureCard.addView(createHairline(activity, dividerColor, density));

        View diceConfigRow = createConfigSubRow(
                activity,
                "自定义模式与预设",
                diceRpsSummaryTv,
                callback.getDiceRpsCompactSummary(),
                "配置 ›",
                () -> showDiceRpsSettingsDialog(activity, callback, () -> {
                    diceRpsHolder.switchView.setChecked(callback.isDiceRpsEnabled());
                    diceRpsSummaryTv.setText(callback.getDiceRpsCompactSummary());
                }));
        featureCard.addView(diceConfigRow);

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

    private static View createConfigSubRow(
            Activity activity,
            String title,
            TextView countTv,
            String initialCountText,
            String actionLabel,
            Runnable onClick) {
        float density = activity.getResources().getDisplayMetrics().density;
        boolean isNight = isNightMode(activity);

        int titleColor = isNight ? 0xFFDADDE3 : 0xFF33363B;
        int countColor = isNight ? 0xFF8E929B : 0xFF8A8F99;
        int actionColor = isNight ? 0xFF36D983 : 0xFF07C160;
        int rowPressed = isNight ? 0xFF363840 : 0xFFEDEFF3;

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(
                Math.round(14f * density),
                Math.round(11f * density),
                Math.round(14f * density),
                Math.round(11f * density));
        row.setBackground(createColorSelector(Color.TRANSPARENT, rowPressed));
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> onClick.run());

        TextView labelTv = new TextView(activity);
        labelTv.setText(title);
        labelTv.setTextSize(14f);
        labelTv.setTextColor(titleColor);
        row.addView(labelTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        countTv.setText(initialCountText);
        countTv.setTextSize(12.5f);
        countTv.setTextColor(countColor);
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        countLp.rightMargin = Math.round(8f * density);
        row.addView(countTv, countLp);

        TextView configTv = new TextView(activity);
        configTv.setText(actionLabel);
        configTv.setTextSize(13.5f);
        configTv.setTypeface(Typeface.DEFAULT_BOLD);
        configTv.setTextColor(actionColor);
        row.addView(configTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return row;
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
        if (activity == null || activity.isFinishing()) {
            return;
        }
        float density = activity.getResources().getDisplayMetrics().density;
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(Math.round(20f * density), Math.round(10f * density),
                Math.round(20f * density), Math.round(4f * density));

        TextView hintTv = new TextView(activity);
        hintTv.setText("支持 {type} 占位符，将自动替换为“图片/语音/视频/表情/卡片/文件”等类型");
        hintTv.setTextSize(12.5f);
        hintTv.setTextColor(isNightMode(activity) ? 0xFF9EA4AE : 0xFF666B75);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.bottomMargin = Math.round(10f * density);
        box.addView(hintTv, hintLp);

        EditText input = new EditText(activity);
        input.setText(callback.getAntiRevokeTipTemplate());
        input.setSelection(input.getText().length());
        input.setSingleLine(false);
        input.setMaxLines(4);
        box.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new AlertDialog.Builder(activity)
                .setTitle("自定义防撤回提示文案")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    String val = input.getText().toString().trim();
                    callback.setAntiRevokeTipTemplate(activity, val);
                    previewTv.setText(callback.getAntiRevokeTipTemplate());
                    Toast.makeText(activity, "已保存防撤回提示文案", Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("恢复默认", (d, w) -> {
                    callback.setAntiRevokeTipTemplate(activity, AntiRevokeHook.DEFAULT_TIP_TEMPLATE);
                    previewTv.setText(callback.getAntiRevokeTipTemplate());
                    Toast.makeText(activity, "已恢复默认提示文案", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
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

    private void showDetailedStatusDialog(Activity activity, Callback callback) {
        final String message = "模块版本：" + VERSION_LABEL + " (libxposed API 102)\n"
                + "设置入口：" + entryPlaceDiag + "\n"
                + "当前进程：" + callback.getProcessName() + "\n"
                + "微信版本：" + callback.getWeChatVersionDesc() + "\n"
                + "DexKit 缓存：" + callback.getDexCacheDiag() + "\n\n"
                + callback.getStatusSummary();

        new AlertDialog.Builder(activity)
                .setTitle("运行状态详情")
                .setMessage(message)
                .setPositiveButton("确定", null)
                .setNeutralButton("复制脱敏诊断", (dialog, which) -> {
                    try {
                        ClipboardManager cm =
                                (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            String sanitized = "设置入口：" + entryPlaceDiag + "\n"
                                    + callback.getSanitizedDiagSummary();
                            cm.setPrimaryClip(ClipData.newPlainText("WxHelperLiteDiag", sanitized));
                            Toast.makeText(activity, "已复制脱敏诊断信息到剪贴板", Toast.LENGTH_SHORT).show();
                        }
                    } catch (Throwable ignored) {
                    }
                })
                .show();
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
        for (XposedInterface.HookHandle handle : handles) {
            try {
                handle.unhook();
            } catch (Throwable ignored) {
            }
        }
        handles.clear();
        addTextOptionMenu = null;
        removeOptionMenu = null;
    }
}
