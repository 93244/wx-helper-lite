package com.wxhelper.lite;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.util.Log;
import android.util.SparseArray;
import android.view.Menu;
import android.view.MenuItem;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.AbsListView;
import android.widget.ImageView;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

final class SnsLongScreenshotHook {

    private static final String TAG = "WxHelperLite";
    private static final int MENU_ID_LONG_SHOT = 0x575810;
    private static final int MENU_ID_FORWARD_VIDEO = 0x575811;
    private static final String MENU_TITLE = "动态长截图";
    private static final String MENU_TITLE_FORWARD_VIDEO = "转发给好友";
    private static final String SNS_UI_PREFIX = "com.tencent.mm.plugin.sns.ui.";
    private static final String CLS_SNS_INFO = "com.tencent.mm.plugin.sns.storage.SnsInfo";
    private static final String CLS_TIMELINE_OBJ = "com.tencent.mm.protocal.protobuf.TimeLineObject";
    private static final int MAX_CACHE_SIZE = 128;
    private static final int MAX_TOKEN_CANDIDATES = 16;

    static final Field VIEW_KEYED_TAGS_FIELD;

    static {
        Field f = null;
        try {
            f = View.class.getDeclaredField("mKeyedTags");
            f.setAccessible(true);
        } catch (Throwable ignored) {
        }
        VIEW_KEYED_TAGS_FIELD = f;
    }

    private static final class RawMomentRef {
        final Object snsInfo;
        final Object tl;
        volatile LongScreenshotRenderer.MomentData parsed;

        RawMomentRef(Object snsInfo, Object tl) {
            this.snsInfo = snsInfo;
            this.tl = tl;
        }

        synchronized LongScreenshotRenderer.MomentData getOrParse() {
            if (parsed == null) {
                parsed = parseMoment(snsInfo, tl);
            }
            return parsed;
        }
    }

    private final Map<String, RawMomentRef> byLocalId = createLruMap();
    private final Map<String, RawMomentRef> bySnsId = createLruMap();
    private final Map<String, RawMomentRef> byText = createLruMap();
    private final IdentityHashMap<Object, Boolean> seenTimelines = new IdentityHashMap<>(256);
    private final List<XposedInterface.HookHandle> activeHandles = new ArrayList<>();

    private volatile WeakReference<View> lastLongPressedView = new WeakReference<>(null);
    private volatile WeakReference<Activity> lastLongPressedActivity = new WeakReference<>(null);
    private volatile long lastLongPressTimeMs = 0L;

    private volatile RawMomentRef lastRawMoment;
    private volatile Class<?> snsInfoClass;
    private volatile Class<?> timelineClass;
    private volatile Method snsGetTimelineMethod;
    private volatile Method snsGetLocalIdMethod;
    private volatile Field snsSystemRowidField;
    private volatile Field snsLocalIdField;
    private volatile Field snsIdField;
    private volatile Field tlIdField;
    private volatile Field tlContentDescField;
    private volatile boolean installed;
    private volatile boolean longShotEnabled = true;
    private volatile boolean videoForwardEnabled = true;
    private volatile String statusDesc = "未初始化";
    private volatile String lastWrapError = "";
    private volatile String lastMenuDiag = "暂无";

    private static <K, V> Map<K, V> createLruMap() {
        return Collections.synchronizedMap(new LinkedHashMap<K, V>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > MAX_CACHE_SIZE;
            }
        });
    }

    synchronized boolean install(XposedModule module, ClassLoader classLoader, String apkPath) {
        return install(module, classLoader, apkPath, null);
    }

    synchronized boolean install(
            XposedModule module, ClassLoader classLoader, String apkPath, DexResolver sharedResolver) {
        uninstall();
        if (classLoader == null) {
            statusDesc = "ClassLoader为空";
            return false;
        }

        boolean timelineHooked = hookSnsInfoTimeline(module, classLoader);
        hookViewLongClick(module);
        boolean popupHooked = hookPopupMenu(module, classLoader, apkPath, sharedResolver);

        this.installed = popupHooked;
        if (popupHooked && timelineHooked) {
            statusDesc = "已挂载(数据+菜单)";
        } else if (popupHooked) {
            statusDesc = "已挂载(仅菜单，数据类未定位)";
        } else {
            statusDesc = "未挂载(MMPopupMenu.tryShow未定位)";
        }
        module.log(Log.INFO, TAG, "SnsLongScreenshotHook status=" + statusDesc);
        return popupHooked;
    }

    private void hookViewLongClick(XposedModule module) {
        Method targetMethod = null;
        try {
            targetMethod = View.class.getDeclaredMethod("performLongClick", float.class, float.class);
        } catch (NoSuchMethodException ignored) {
            try {
                targetMethod = View.class.getDeclaredMethod("performLongClick");
            } catch (Throwable ignored2) {
            }
        } catch (Throwable ignored) {
        }
        if (targetMethod == null) {
            return;
        }
        try {
            XposedInterface.HookHandle h = module.hook(targetMethod)
                    .setId("wx-helper-lite.sns.long-click")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (self instanceof View) {
                            View v = (View) self;
                            Activity act = unwrapActivity(v.getContext());
                            if (act != null && act.getClass().getName().startsWith(SNS_UI_PREFIX)) {
                                lastLongPressedView = new WeakReference<>(v);
                                lastLongPressedActivity = new WeakReference<>(act);
                                lastLongPressTimeMs = System.currentTimeMillis();
                            }
                        }
                        return chain.proceed();
                    });
            activeHandles.add(h);
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook View.performLongClick", t);
        }
    }

    private boolean hookSnsInfoTimeline(XposedModule module, ClassLoader classLoader) {
        try {
            Class<?> sClass = Class.forName(CLS_SNS_INFO, false, classLoader);
            Class<?> tClass = Class.forName(CLS_TIMELINE_OBJ, false, classLoader);
            this.snsInfoClass = sClass;
            this.timelineClass = tClass;

            this.snsGetLocalIdMethod = findNoArgMethodUp(sClass, "getLocalid");
            this.snsSystemRowidField = findFirstFieldUp(sClass, "systemRowid", "localid", "localId", "field_localId");
            this.snsLocalIdField = findFirstFieldUp(sClass, "field_localId", "localId", "localid");
            this.snsIdField = findFirstFieldUp(sClass, "field_snsId", "snsId");
            this.tlIdField = findFirstFieldUp(tClass, "Id", "id");
            this.tlContentDescField = findFirstFieldUp(tClass, "ContentDesc", "contentDesc");

            int count = 0;
            Class<?> cur = sClass;
            while (cur != null && cur != Object.class && !cur.getName().startsWith("android.")) {
                for (Method m : cur.getDeclaredMethods()) {
                    if (m.getParameterCount() == 0 && tClass.equals(m.getReturnType())) {
                        m.setAccessible(true);
                        if (this.snsGetTimelineMethod == null) {
                            this.snsGetTimelineMethod = m;
                        }
                        XposedInterface.HookHandle h = module.hook(m)
                                .setId("wx-helper-lite.sns.get-timeline." + m.getName())
                                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                                .intercept(chain -> {
                                    Object tl = chain.proceed();
                                    Object snsInfo = chain.getThisObject();
                                    if (snsInfo != null && tl != null) {
                                        recordRawMomentFast(snsInfo, tl);
                                    }
                                    return tl;
                                });
                        activeHandles.add(h);
                        count++;
                    }
                }
                cur = cur.getSuperclass();
            }
            module.log(Log.INFO, TAG, "Hooked SnsInfo timeline getters count=" + count);
            return count > 0;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook SnsInfo timeline getters", t);
            return false;
        }
    }

    private static Method findNoArgMethodUp(Class<?> startClass, String name) {
        Class<?> cur = startClass;
        while (cur != null && cur != Object.class && !cur.getName().startsWith("android.")) {
            try {
                Method m = cur.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
                break;
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static Field findFirstFieldUp(Class<?> startClass, String... names) {
        for (String name : names) {
            Class<?> cur = startClass;
            while (cur != null && cur != Object.class && !cur.getName().startsWith("android.")) {
                try {
                    Field f = cur.getDeclaredField(name);
                    f.setAccessible(true);
                    return f;
                } catch (NoSuchFieldException ignored) {
                } catch (Throwable ignored) {
                    break;
                }
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private void recordRawMomentFast(Object snsInfo, Object tl) {
        synchronized (seenTimelines) {
            if (seenTimelines.containsKey(tl)) {
                return;
            }
            if (seenTimelines.size() >= 256) {
                seenTimelines.clear();
            }
            seenTimelines.put(tl, Boolean.TRUE);
        }

        RawMomentRef ref = new RawMomentRef(snsInfo, tl);
        lastRawMoment = ref;

        try {
            if (snsGetLocalIdMethod != null) {
                Object res = snsGetLocalIdMethod.invoke(snsInfo);
                if (res instanceof String) {
                    String s = (String) res;
                    if (!s.isEmpty() && (s.startsWith("sns_") || s.length() >= 8)) {
                        byLocalId.put(s, ref);
                    }
                }
            }
            if (snsSystemRowidField != null) {
                Object v = snsSystemRowidField.get(snsInfo);
                if (v instanceof Number && ((Number) v).longValue() > 0L) {
                    byLocalId.put("sns_table_" + ((Number) v).longValue(), ref);
                }
            } else if (snsLocalIdField != null) {
                Object v = snsLocalIdField.get(snsInfo);
                if (v instanceof Number && ((Number) v).longValue() > 0L) {
                    byLocalId.put("sns_table_" + ((Number) v).longValue(), ref);
                }
            }
            if (snsIdField != null) {
                Object v = snsIdField.get(snsInfo);
                if (v instanceof Number && ((Number) v).longValue() != 0L) {
                    long num = ((Number) v).longValue();
                    bySnsId.put(String.valueOf(num), ref);
                    bySnsId.put(Long.toUnsignedString(num), ref);
                }
            }
            if (tlIdField != null) {
                Object v = tlIdField.get(tl);
                if (v instanceof String && !((String) v).isEmpty()) {
                    bySnsId.put((String) v, ref);
                }
            }
            if (tlContentDescField != null) {
                Object v = tlContentDescField.get(tl);
                if (v instanceof String) {
                    String desc = ((String) v).trim();
                    if (!desc.isEmpty()) {
                        byText.put(desc, ref);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean hookPopupMenu(
            XposedModule module, ClassLoader classLoader, String apkPath, DexResolver sharedResolver) {
        Method tryShowMethod;
        DexResolver ownedResolver = null;
        try {
            DexResolver resolver = sharedResolver != null
                    ? sharedResolver
                    : (ownedResolver = new DexResolver(module, classLoader, apkPath));
            tryShowMethod = resolver.findMethodByStringsAnd(
                    "MicroMsg.MMPopupMenu", "is swiping, PASS tryShow");
            if (tryShowMethod == null) {
                tryShowMethod = resolver.findMethodByString("is swiping, PASS tryShow");
            }
        } finally {
            if (ownedResolver != null) {
                ownedResolver.close();
            }
        }

        if (tryShowMethod == null) {
            module.log(Log.WARN, TAG, "MMPopupMenu.tryShow not found");
            return false;
        }

        try {
            XposedInterface.HookHandle handle = module.hook(tryShowMethod)
                    .setId("wx-helper-lite.sns.popup-show")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (longShotEnabled || videoForwardEnabled) {
                            onBeforePopupShow(module, chain.getThisObject());
                        }
                        return chain.proceed();
                    });
            activeHandles.add(handle);
            module.log(Log.INFO, TAG, "Hooked MMPopupMenu.tryShow: " + tryShowMethod);
            return true;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook MMPopupMenu.tryShow", t);
            return false;
        }
    }

    private void onBeforePopupShow(XposedModule module, Object popupMenu) {
        if (popupMenu == null) {
            return;
        }
        Activity activity = findActivityFromObject(popupMenu);
        if (activity == null || !activity.getClass().getName().startsWith(SNS_UI_PREFIX)) {
            return;
        }

        Menu menu = findMenuFieldValue(popupMenu);
        if (menu == null) {
            return;
        }
        if (isCommentOnlyMenu(menu)
                || menu.findItem(MENU_ID_LONG_SHOT) != null
                || menu.findItem(MENU_ID_FORWARD_VIDEO) != null) {
            return;
        }

        View anchorView = resolveExactAnchorView(activity, popupMenu);
        float density = activity.getResources().getDisplayMetrics().density;
        LongScreenshotRenderer.MomentData momentData = resolveMomentData(activity, anchorView);
        this.lastMenuDiag = "anchor="
                + (anchorView != null ? anchorView.getClass().getSimpleName() : "null")
                + ", hit=" + (momentData != null)
                + ", nonPhoto=" + (momentData != null && momentData.nonPhotoPost)
                + ", video=" + (momentData != null && momentData.hasVideo())
                + ", imgs=" + (momentData != null ? momentData.images.size() : 0);

        if (momentData != null && momentData.hasVideo() && momentData.nonPhotoPost) {
            View rowContainer = findMomentRowContainer(anchorView);
            String localVideoPath = findLocalVideoPathInRow(rowContainer);
            LongScreenshotRenderer.VideoSource readyVideo = (localVideoPath != null)
                    ? momentData.video.withLocalPath(localVideoPath)
                    : momentData.video;

            List<LongScreenshotRenderer.ImageSource> videoShotSources = Collections.emptyList();
            if (!momentData.text.isEmpty()) {
                View searchRoot = resolvePhotoSearchRoot(activity, anchorView);
                if (searchRoot != null) {
                    videoShotSources = collectMomentPhotoSources(searchRoot, density);
                }
                if (videoShotSources.isEmpty()
                        && ((readyVideo.thumbUrl != null && !readyVideo.thumbUrl.isEmpty())
                        || (readyVideo.mediaId != null && !readyVideo.mediaId.isEmpty()))) {
                    videoShotSources = Collections.singletonList(
                            new LongScreenshotRenderer.ImageSource(
                                    readyVideo.thumbUrl,
                                    readyVideo.thumbUrl,
                                    readyVideo.mediaId,
                                    readyVideo.tokenCandidates,
                                    readyVideo.urlIdx,
                                    readyVideo.encKeyCandidates,
                                    null,
                                    false));
                }
            }

            final LongScreenshotRenderer.MomentData readyData = new LongScreenshotRenderer.MomentData(
                    momentData.localId,
                    momentData.snsId,
                    momentData.text,
                    momentData.createTimeSec,
                    videoShotSources,
                    momentData.nonPhotoPost,
                    readyVideo);

            final AtomicBoolean triggered = new AtomicBoolean(false);
            boolean addedAny = false;
            if (longShotEnabled && readyData.hasImages()) {
                MenuItem longShotItem = menu.add(0, MENU_ID_LONG_SHOT, 0, MENU_TITLE);
                if (longShotItem != null) {
                    addedAny = true;
                    longShotItem.setOnMenuItemClickListener(item -> {
                        if (triggered.compareAndSet(false, true)) {
                            triggerLongShot(popupMenu, activity, readyData);
                        }
                        return true;
                    });
                }
            }
            if (videoForwardEnabled) {
                MenuItem forwardItem = menu.add(0, MENU_ID_FORWARD_VIDEO, 0, MENU_TITLE_FORWARD_VIDEO);
                if (forwardItem != null) {
                    addedAny = true;
                    forwardItem.setOnMenuItemClickListener(item -> {
                        if (triggered.compareAndSet(false, true)) {
                            triggerVideoForward(popupMenu, activity, readyData);
                        }
                        return true;
                    });
                }
            }
            if (addedAny) {
                wrapMenuItemSelectedListener(module, popupMenu, activity, readyData, triggered);
            }
            return;
        }

        if ((momentData != null && momentData.nonPhotoPost) || !longShotEnabled) {
            return;
        }

        if (momentData == null || !momentData.hasImages()) {
            View searchRoot = resolvePhotoSearchRoot(activity, anchorView);
            if (searchRoot != null) {
                if (isPureVideoRow(searchRoot, density)) {
                    return;
                }
                List<LongScreenshotRenderer.ImageSource> viewSources =
                        collectMomentPhotoSources(searchRoot, density);
                if (!viewSources.isEmpty()) {
                    if (momentData != null) {
                        String text = !momentData.text.isEmpty()
                                ? momentData.text
                                : pickCaptionFromContainer(searchRoot);
                        momentData = new LongScreenshotRenderer.MomentData(
                                momentData.localId,
                                momentData.snsId,
                                text,
                                momentData.createTimeSec,
                                viewSources);
                    } else {
                        String caption = pickCaptionFromContainer(searchRoot);
                        momentData = new LongScreenshotRenderer.MomentData(
                                "", "", caption, 0L, viewSources);
                    }
                }
            }
        }

        if (momentData == null || !momentData.hasImages()) {
            return;
        }

        attachFallbackBitmaps(activity, anchorView, momentData, density);
        final LongScreenshotRenderer.MomentData readyData = momentData;
        final AtomicBoolean triggered = new AtomicBoolean(false);
        MenuItem addedItem = menu.add(0, MENU_ID_LONG_SHOT, 0, MENU_TITLE);
        if (addedItem != null) {
            addedItem.setOnMenuItemClickListener(item -> {
                if (triggered.compareAndSet(false, true)) {
                    triggerLongShot(popupMenu, activity, readyData);
                }
                return true;
            });
        }
        wrapMenuItemSelectedListener(module, popupMenu, activity, readyData, triggered);
    }

    private View resolveExactAnchorView(Activity activity, Object popupMenu) {
        View longPressed = lastLongPressedView.get();
        Activity longAct = lastLongPressedActivity.get();
        if (longPressed != null
                && longAct == activity
                && (System.currentTimeMillis() - lastLongPressTimeMs) < 3000L
                && isViewInActivityWindow(activity, longPressed)) {
            return longPressed;
        }
        return findAnchorView(activity, popupMenu);
    }

    static boolean isViewInActivityWindow(Activity activity, View view) {
        if (activity == null || view == null || activity.getWindow() == null) {
            return false;
        }
        View decorRoot = activity.getWindow().getDecorView().getRootView();
        return view != decorRoot && view.getRootView() == decorRoot;
    }

    private static View resolvePhotoSearchRoot(Activity activity, View anchorView) {
        View rowContainer = findMomentRowContainer(anchorView);
        if (rowContainer != null) {
            return rowContainer;
        }
        if (activity != null && activity.getClass().getName().endsWith("SnsCommentDetailUI")
                && activity.getWindow() != null) {
            return activity.getWindow().getDecorView();
        }
        return null;
    }

    private static void triggerLongShot(
            Object popupMenu,
            Activity activity,
            LongScreenshotRenderer.MomentData momentData) {
        dismissPopupWindows(popupMenu);
        if (activity != null && momentData != null) {
            activity.runOnUiThread(() -> {
                LongScreenshotRenderer.MomentData snapped = momentData.snapshotFallbackBitmaps();
                LongScreenshotDialog.show(activity, snapped);
            });
        }
    }

    private static void triggerVideoForward(
            Object popupMenu,
            Activity activity,
            LongScreenshotRenderer.MomentData momentData) {
        dismissPopupWindows(popupMenu);
        if (activity != null && momentData != null && momentData.hasVideo()) {
            activity.runOnUiThread(() ->
                    SnsVideoForwarder.forwardToFriend(activity, momentData.video));
        }
    }

    private static boolean isCommentOnlyMenu(Menu menu) {
        boolean hasReply = false;
        boolean hasPostMenu = false;
        for (int i = 0; i < menu.size(); i++) {
            CharSequence cs = menu.getItem(i).getTitle();
            if (cs == null) {
                continue;
            }
            String title = cs.toString();
            if ("回复".equals(title)) {
                hasReply = true;
            } else if ("收藏".equals(title) || "编辑".equals(title) || "转发到朋友圈".equals(title)) {
                hasPostMenu = true;
            }
        }
        return hasReply && !hasPostMenu;
    }

    private void wrapMenuItemSelectedListener(
            XposedModule module,
            Object popupMenu,
            Activity activity,
            LongScreenshotRenderer.MomentData momentData,
            AtomicBoolean triggered) {
        FieldHolder holder = findMenuListenerHolder(popupMenu);
        if (holder == null) {
            this.lastWrapError = "未找到菜单点击监听字段(" + popupMenu.getClass().getSimpleName() + ")";
            module.log(Log.WARN, TAG, lastWrapError);
            return;
        }

        try {
            Object original = holder.field.get(holder.owner);
            if (original == null) {
                return;
            }

            if (Proxy.isProxyClass(original.getClass())) {
                InvocationHandler ih = Proxy.getInvocationHandler(original);
                if (ih instanceof MenuListenerProxy) {
                    ((MenuListenerProxy) ih).updateContext(popupMenu, activity, momentData, triggered);
                    this.lastWrapError = "";
                    return;
                }
            }

            Class<?> listenerInterface = holder.field.getType();
            if (!listenerInterface.isInterface()) {
                for (Class<?> iface : original.getClass().getInterfaces()) {
                    if (isTwoArgMenuSelectInterface(iface)) {
                        listenerInterface = iface;
                        break;
                    }
                }
            }
            if (!listenerInterface.isInterface()) {
                this.lastWrapError = "监听字段非接口类型: " + listenerInterface.getName();
                return;
            }

            ClassLoader ifaceCl = listenerInterface.getClassLoader();
            if (ifaceCl == null) {
                ifaceCl = popupMenu.getClass().getClassLoader();
            }

            MenuListenerProxy handler = new MenuListenerProxy(
                    popupMenu, original, activity, momentData, triggered);
            Object proxy = Proxy.newProxyInstance(
                    ifaceCl,
                    new Class<?>[] { listenerInterface },
                    handler);
            holder.field.set(holder.owner, proxy);
            this.lastWrapError = "";
        } catch (Throwable t) {
            this.lastWrapError = "包装菜单监听失败: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            module.log(Log.WARN, TAG, lastWrapError, t);
        }
    }

    private static final class MenuListenerProxy implements InvocationHandler {
        private final Object original;
        private volatile Object popupMenu;
        private volatile Activity activity;
        private volatile LongScreenshotRenderer.MomentData momentData;
        private volatile AtomicBoolean triggered;

        MenuListenerProxy(
                Object popupMenu,
                Object original,
                Activity activity,
                LongScreenshotRenderer.MomentData momentData,
                AtomicBoolean triggered) {
            this.popupMenu = popupMenu;
            this.original = original;
            this.activity = activity;
            this.momentData = momentData;
            this.triggered = triggered;
        }

        void updateContext(
                Object popupMenu,
                Activity activity,
                LongScreenshotRenderer.MomentData momentData,
                AtomicBoolean triggered) {
            this.popupMenu = popupMenu;
            this.activity = activity;
            this.momentData = momentData;
            this.triggered = triggered;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (args != null && args.length >= 1 && args[0] instanceof MenuItem) {
                MenuItem item = (MenuItem) args[0];
                int id = item.getItemId();
                if (id == MENU_ID_LONG_SHOT) {
                    AtomicBoolean flag = this.triggered;
                    if (flag == null || flag.compareAndSet(false, true)) {
                        triggerLongShot(popupMenu, activity, momentData);
                    }
                    return null;
                } else if (id == MENU_ID_FORWARD_VIDEO) {
                    AtomicBoolean flag = this.triggered;
                    if (flag == null || flag.compareAndSet(false, true)) {
                        triggerVideoForward(popupMenu, activity, momentData);
                    }
                    return null;
                }
            }
            return method.invoke(original, args);
        }
    }

    private LongScreenshotRenderer.MomentData resolveMomentData(Activity activity, View anchorView) {
        View rowContainer = findMomentRowContainer(anchorView);

        // 1. Walk anchorView up to rowContainer (strictly stopping at list/root boundary),
        // inspecting getTag(), mKeyedTags, RecyclerView LayoutParams ViewHolder, and com.tencent.mm.* View fields.
        View current = anchorView;
        for (int depth = 0; current != null && depth < 24; depth++) {
            String curName = current.getClass().getName();
            if (current instanceof AbsListView
                    || current instanceof ScrollView
                    || curName.contains("RecyclerView")
                    || current.getId() == android.R.id.content
                    || curName.contains("DecorView")) {
                break;
            }

            LongScreenshotRenderer.MomentData found = extractFromTagObject(current.getTag(), 4);
            if (found != null) {
                return found;
            }
            found = extractFromKeyedTags(current);
            if (found != null) {
                return found;
            }
            found = extractFromLayoutParams(current);
            if (found != null) {
                return found;
            }
            if (!isFrameworkClass(curName)) {
                found = extractFromViewFields(current, 4);
                if (found != null) {
                    return found;
                }
            }

            if (current == rowContainer) {
                break;
            }
            ViewParent parent = current.getParent();
            current = parent instanceof View ? (View) parent : null;
        }

        // 2. Inspect rowContainer descendant custom views & filtered caption texts within this single row.
        if (rowContainer != null) {
            if (rowContainer instanceof ViewGroup) {
                LongScreenshotRenderer.MomentData fromChild =
                        scanDescendantCustomViews((ViewGroup) rowContainer, 2);
                if (fromChild != null) {
                    return fromChild;
                }
            }
            List<String> rowTexts = new ArrayList<>();
            collectCaptionTexts(rowContainer, rowTexts);
            for (String t : rowTexts) {
                RawMomentRef ref = byText.get(t);
                if (ref != null) {
                    return ref.getOrParse();
                }
            }
        }

        // 3. In SnsCommentDetailUI, inspect all Intent extras, Activity fields, or lastRawMoment.
        if (activity.getClass().getName().endsWith("SnsCommentDetailUI")) {
            LongScreenshotRenderer.MomentData fromIntent = resolveFromIntent(activity.getIntent());
            if (fromIntent != null) {
                return fromIntent;
            }
            LongScreenshotRenderer.MomentData fromActivity = findMomentInObjectFields(activity);
            if (fromActivity != null) {
                return fromActivity;
            }
            RawMomentRef lastRef = this.lastRawMoment;
            if (lastRef != null) {
                return lastRef.getOrParse();
            }
        }

        return null;
    }

    private LongScreenshotRenderer.MomentData scanDescendantCustomViews(ViewGroup group, int depth) {
        if (group == null || depth <= 0) {
            return null;
        }
        int count = Math.min(group.getChildCount(), 32);
        for (int i = 0; i < count; i++) {
            View child = group.getChildAt(i);
            if (child == null) {
                continue;
            }
            LongScreenshotRenderer.MomentData found = extractFromLayoutParams(child);
            if (found != null) {
                return found;
            }
            if (!isFrameworkClass(child.getClass().getName())) {
                found = extractFromViewFields(child, 3);
                if (found != null) {
                    return found;
                }
            }
            if (depth > 1 && child instanceof ViewGroup && !isExcludedSnsSubtree(child)) {
                found = scanDescendantCustomViews((ViewGroup) child, depth - 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private LongScreenshotRenderer.MomentData extractFromLayoutParams(View view) {
        if (view == null) {
            return null;
        }
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        if (lp == null) {
            return null;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(view);
        visited.add(lp);
        Class<?> cls = lp.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(lp);
                    if (val == null || !visited.add(val)) {
                        continue;
                    }
                    String name = val.getClass().getName();
                    boolean relevant = !isFrameworkClass(name)
                            || (snsInfoClass != null && snsInfoClass.isInstance(val))
                            || (timelineClass != null && timelineClass.isInstance(val));
                    if (relevant) {
                        LongScreenshotRenderer.MomentData found = extractFromTagObject(val, 4, visited);
                        if (found != null) {
                            return found;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private LongScreenshotRenderer.MomentData resolveFromIntent(Intent intent) {
        if (intent == null) {
            return null;
        }
        Bundle extras = intent.getExtras();
        if (extras == null) {
            return null;
        }
        for (String key : extras.keySet()) {
            Object val = extras.get(key);
            if (val instanceof String) {
                String s = (String) val;
                RawMomentRef ref = byLocalId.get(s);
                if (ref != null) return ref.getOrParse();
                ref = bySnsId.get(s);
                if (ref != null) return ref.getOrParse();
            } else if (val instanceof Number) {
                long num = ((Number) val).longValue();
                if (num != 0L) {
                    if (key != null && key.toLowerCase(Locale.US).contains("local")) {
                        RawMomentRef ref = byLocalId.get("sns_table_" + num);
                        if (ref != null) return ref.getOrParse();
                        ref = byLocalId.get(String.valueOf(num));
                        if (ref != null) return ref.getOrParse();
                    } else if (Math.abs(num) > 1_000_000_000L) {
                        RawMomentRef ref = bySnsId.get(String.valueOf(num));
                        if (ref != null) return ref.getOrParse();
                        ref = bySnsId.get(Long.toUnsignedString(num));
                        if (ref != null) return ref.getOrParse();
                    }
                }
            }
        }
        return null;
    }

    private LongScreenshotRenderer.MomentData extractFromViewFields(View view, int maxDepth) {
        if (view == null || maxDepth <= 0) {
            return null;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        visited.add(view);
        Class<?> cls = view.getClass();
        while (cls != null && cls != View.class && cls != Object.class) {
            String clsName = cls.getName();
            if (isFrameworkClass(clsName)) {
                break;
            }
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(view);
                    if (val == null || !visited.add(val) || isUiOrSystemObject(val)) {
                        continue;
                    }
                    LongScreenshotRenderer.MomentData found = extractFromTagObject(val, maxDepth - 1, visited);
                    if (found != null) {
                        return found;
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    static boolean isFrameworkClass(String name) {
        if (name == null) {
            return true;
        }
        return name.startsWith("android.")
                || name.startsWith("androidx.")
                || name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("kotlin.")
                || name.startsWith("kotlinx.")
                || name.startsWith("dalvik.")
                || name.startsWith("sun.")
                || name.startsWith("com.android.")
                || name.startsWith("com.google.")
                || name.startsWith("org.json.")
                || name.startsWith("org.xml.")
                || name.startsWith("org.w3c.");
    }

    static boolean isUiOrSystemObject(Object val) {
        if (val instanceof View || val instanceof Context || val instanceof Drawable || val instanceof Bitmap) {
            return true;
        }
        if (val instanceof String || val instanceof Number) {
            return false;
        }
        return isFrameworkClass(val.getClass().getName());
    }

    private LongScreenshotRenderer.MomentData extractFromKeyedTags(View view) {
        if (VIEW_KEYED_TAGS_FIELD == null || view == null) {
            return null;
        }
        try {
            Object raw = VIEW_KEYED_TAGS_FIELD.get(view);
            if (raw instanceof SparseArray) {
                SparseArray<?> arr = (SparseArray<?>) raw;
                for (int i = 0; i < arr.size(); i++) {
                    LongScreenshotRenderer.MomentData found = extractFromTagObject(arr.valueAt(i), 3);
                    if (found != null) {
                        return found;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private LongScreenshotRenderer.MomentData extractFromTagObject(Object obj, int maxDepth) {
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return extractFromTagObject(obj, maxDepth, visited);
    }

    private LongScreenshotRenderer.MomentData extractFromTagObject(
            Object obj,
            int maxDepth,
            Set<Object> visited) {
        if (obj == null || maxDepth < 0 || visited.size() > 64) {
            return null;
        }
        if (snsInfoClass != null && snsInfoClass.isInstance(obj)) {
            return captureFromSnsInfoOnly(obj);
        }
        if (timelineClass != null && timelineClass.isInstance(obj)) {
            return parseMoment(null, obj);
        }
        if (obj instanceof String) {
            String s = (String) obj;
            RawMomentRef ref = byLocalId.get(s);
            if (ref != null) return ref.getOrParse();
            ref = bySnsId.get(s);
            if (ref != null) return ref.getOrParse();
            return null;
        }
        if (obj instanceof Number) {
            long val = ((Number) obj).longValue();
            if (Math.abs(val) > 1_000_000_000L) {
                RawMomentRef ref = bySnsId.get(String.valueOf(val));
                if (ref != null) return ref.getOrParse();
                ref = bySnsId.get(Long.toUnsignedString(val));
                if (ref != null) return ref.getOrParse();
            }
            return null;
        }

        if (isUiOrSystemObject(obj)) {
            return null;
        }

        if (!isFrameworkClass(obj.getClass().getName())) {
            LongScreenshotRenderer.MomentData viaGetter = invokeZeroArgTimelineOrSnsGetter(obj);
            if (viaGetter != null) {
                return viaGetter;
            }
        }

        if (maxDepth == 0) {
            return null;
        }

        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            String clsName = cls.getName();
            if (isFrameworkClass(clsName)) {
                break;
            }
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null || val == obj || !visited.add(val)) {
                        continue;
                    }
                    LongScreenshotRenderer.MomentData found = extractFromTagObject(val, maxDepth - 1, visited);
                    if (found != null) {
                        return found;
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private LongScreenshotRenderer.MomentData invokeZeroArgTimelineOrSnsGetter(Object target) {
        if (target == null || (timelineClass == null && snsInfoClass == null)) {
            return null;
        }
        Class<?> cur = target.getClass();
        while (cur != null && cur != Object.class) {
            if (isFrameworkClass(cur.getName())) {
                break;
            }
            for (Method m : cur.getDeclaredMethods()) {
                if (m.getParameterCount() != 0) {
                    continue;
                }
                Class<?> ret = m.getReturnType();
                if (timelineClass != null && timelineClass.equals(ret)) {
                    try {
                        m.setAccessible(true);
                        Object tl = m.invoke(target);
                        if (tl != null) {
                            return parseMoment(null, tl);
                        }
                    } catch (Throwable ignored) {
                    }
                } else if (snsInfoClass != null && snsInfoClass.equals(ret)) {
                    try {
                        m.setAccessible(true);
                        Object info = m.invoke(target);
                        if (info != null) {
                            return captureFromSnsInfoOnly(info);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    private LongScreenshotRenderer.MomentData findMomentInObjectFields(Object target) {
        Class<?> cls = target.getClass();
        while (cls != null && cls != Object.class && !cls.getName().startsWith("android.")) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(target);
                    if (val == null) {
                        continue;
                    }
                    if (snsInfoClass != null && snsInfoClass.isInstance(val)) {
                        return captureFromSnsInfoOnly(val);
                    }
                    if (timelineClass != null && timelineClass.isInstance(val)) {
                        return parseMoment(null, val);
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private LongScreenshotRenderer.MomentData captureFromSnsInfoOnly(Object snsInfo) {
        try {
            Method cachedGetter = this.snsGetTimelineMethod;
            if (cachedGetter != null) {
                Object tl = cachedGetter.invoke(snsInfo);
                if (tl != null) {
                    return parseMoment(snsInfo, tl);
                }
            }
            if (timelineClass != null) {
                Class<?> cur = snsInfo.getClass();
                while (cur != null && cur != Object.class && !cur.getName().startsWith("android.")) {
                    for (Method m : cur.getDeclaredMethods()) {
                        if (m.getParameterCount() == 0 && timelineClass.equals(m.getReturnType())) {
                            m.setAccessible(true);
                            Object tl = m.invoke(snsInfo);
                            if (tl != null) {
                                return parseMoment(snsInfo, tl);
                            }
                        }
                    }
                    cur = cur.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static LongScreenshotRenderer.MomentData parseMoment(Object snsInfo, Object tl) {
        if (tl == null) {
            return null;
        }
        try {
            List<String> localKeys = extractLocalIdKeys(snsInfo);
            List<String> snsKeys = extractSnsIdKeys(snsInfo, tl);
            String text = extractText(tl);
            long createTime = extractCreateTime(snsInfo, tl);
            int contentStyle = extractContentStyle(tl);
            boolean isVideoPost = (contentStyle == 15) || hasOnlyVideoMedia(tl);
            boolean nonPhoto = isNonPhotoContentStyle(contentStyle) || isVideoPost;
            List<LongScreenshotRenderer.ImageSource> images =
                    nonPhoto ? Collections.emptyList() : extractImageSources(tl);
            LongScreenshotRenderer.VideoSource video =
                    isVideoPost ? extractVideoSource(tl, contentStyle) : null;

            String primaryLocal = localKeys.isEmpty() ? "" : localKeys.get(0);
            String primarySns = snsKeys.isEmpty() ? "" : snsKeys.get(0);

            return new LongScreenshotRenderer.MomentData(
                    primaryLocal, primarySns, text, createTime, images, nonPhoto, video);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<String> extractLocalIdKeys(Object snsInfo) {
        Set<String> keys = new LinkedHashSet<>();
        if (snsInfo == null) {
            return Collections.emptyList();
        }
        try {
            Method m = snsInfo.getClass().getMethod("getLocalid");
            Object res = m.invoke(snsInfo);
            if (res instanceof String) {
                String s = (String) res;
                if (!s.isEmpty() && (s.startsWith("sns_") || s.length() >= 8)) {
                    keys.add(s);
                }
            }
        } catch (Throwable ignored) {
        }
        String[] idFields = new String[] { "systemRowid", "localid", "localId", "field_localId" };
        for (String fieldName : idFields) {
            Number num = readNumberField(snsInfo, fieldName);
            if (num != null && num.longValue() > 0L) {
                keys.add("sns_table_" + num.longValue());
            }
        }
        return new ArrayList<>(keys);
    }

    private static List<String> extractSnsIdKeys(Object snsInfo, Object tl) {
        List<String> keys = new ArrayList<>();
        String tlId = readStringField(tl, "Id", "id");
        if (tlId != null && !tlId.isEmpty()) {
            keys.add(tlId);
        }
        if (snsInfo != null) {
            Number num = readNumberField(snsInfo, "field_snsId", "snsId");
            if (num != null && num.longValue() != 0L) {
                long v = num.longValue();
                String signed = String.valueOf(v);
                String unsigned = Long.toUnsignedString(v);
                if (!keys.contains(signed)) keys.add(signed);
                if (!keys.contains(unsigned)) keys.add(unsigned);
            }
        }
        return keys;
    }

    private static String extractText(Object tl) {
        String desc = readStringField(tl, "ContentDesc", "contentDesc");
        return desc != null ? desc : "";
    }

    private static long extractCreateTime(Object snsInfo, Object tl) {
        Number tlTime = readNumberField(tl, "CreateTime", "createTime");
        if (tlTime != null && tlTime.longValue() > 0) {
            return tlTime.longValue();
        }
        if (snsInfo != null) {
            Number sTime = readNumberField(snsInfo, "field_createTime", "createTime");
            if (sTime != null && sTime.longValue() > 0) {
                return sTime.longValue();
            }
        }
        return 0L;
    }

    private static Integer readFirstDeclaredIntField(Object obj) {
        if (obj == null) {
            return null;
        }
        for (Field f : obj.getClass().getDeclaredFields()) {
            int mods = f.getModifiers();
            if (f.getType() == int.class && !Modifier.isStatic(mods) && !Modifier.isFinal(mods)) {
                try {
                    f.setAccessible(true);
                    return f.getInt(obj);
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static int extractContentStyle(Object tl) {
        Object contentObj = readObjectField(tl, "ContentObj", "ContentObject", "contentObj");
        if (contentObj == null) {
            contentObj = findProtobufChildWithList(tl);
        }
        if (contentObj == null) {
            return -1;
        }
        Number styleNum = readNumberField(contentObj, "ContentStyle", "contentStyle", "Style", "style");
        if (styleNum != null) {
            return styleNum.intValue();
        }
        Integer firstInt = readFirstDeclaredIntField(contentObj);
        if (firstInt != null && firstInt >= 1 && firstInt <= 100) {
            return firstInt;
        }
        return -1;
    }

    private static int extractMediaType(Object media) {
        Number typeNum = readNumberField(media, "Type", "type");
        if (typeNum != null) {
            return typeNum.intValue();
        }
        Integer firstInt = readFirstDeclaredIntField(media);
        if (firstInt != null && firstInt >= 1 && firstInt <= 30) {
            return firstInt;
        }
        return -1;
    }

    private static List<String> extractDirectHttpStrings(Object media) {
        List<String> urls = new ArrayList<>();
        if (media == null) {
            return urls;
        }
        for (Field f : media.getClass().getDeclaredFields()) {
            if (f.getType() != String.class || Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            if (f.getName().toLowerCase(Locale.US).contains("live")) {
                continue;
            }
            try {
                f.setAccessible(true);
                Object v = f.get(media);
                if (v instanceof String) {
                    String s = (String) v;
                    if (s.startsWith("http") && !urls.contains(s)) {
                        urls.add(s);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return urls;
    }

    private static boolean isVideoMediaItem(Object media, int contentStyle) {
        if (media == null) {
            return false;
        }
        int mediaType = extractMediaType(media);
        if (mediaType == 6) {
            return true;
        }
        Object urlObj = readObjectField(media, "Url", "url");
        String namedUrl = extractUrlString(urlObj);
        if (LongScreenshotRenderer.isVideoUrl(namedUrl)) {
            return true;
        }
        for (String u : extractDirectHttpStrings(media)) {
            if (LongScreenshotRenderer.isVideoUrl(u)) {
                return true;
            }
        }
        return contentStyle == 15 && mediaType != 2;
    }

    private static boolean isNonPhotoContentStyle(int contentStyle) {
        return contentStyle == 2
                || contentStyle == 4
                || contentStyle == 5
                || contentStyle == 15
                || contentStyle == 28
                || contentStyle == 36
                || contentStyle == 42
                || contentStyle == 43;
    }

    private static List<Collection<?>> collectMediaLists(Object contentObj) {
        Collection<?> namedList = readListField(contentObj, "MediaObjList", "mediaList", "MediaList");
        if (namedList != null && !namedList.isEmpty()) {
            return Collections.<Collection<?>>singletonList(namedList);
        }
        List<Collection<?>> rawLists = new ArrayList<>();
        collectAllNonEmptyCollections(contentObj, rawLists);
        if (rawLists.isEmpty()) {
            collectCollectionsFromChildren(contentObj, rawLists);
        }
        List<Collection<?>> filtered = new ArrayList<>();
        for (Collection<?> col : rawLists) {
            if (collectionHasHttpUrl(col)) {
                filtered.add(col);
            }
        }
        return filtered.isEmpty() ? rawLists : filtered;
    }

    private static boolean collectionHasHttpUrl(Collection<?> col) {
        if (col == null) {
            return false;
        }
        for (Object item : col) {
            if (item == null || item instanceof String || item instanceof Number) {
                continue;
            }
            String u = extractUrlString(readObjectField(item, "Url", "url"));
            if (u != null && u.startsWith("http")) {
                return true;
            }
            String t = extractUrlString(readObjectField(item, "Thumb", "thumb"));
            if (t != null && t.startsWith("http")) {
                return true;
            }
            if (!findUrlsInMediaObject(item, true).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static LongScreenshotRenderer.VideoSource extractVideoSource(Object tl, int contentStyle) {
        Object contentObj = readObjectField(tl, "ContentObj", "ContentObject", "contentObj");
        if (contentObj == null) {
            contentObj = findProtobufChildWithList(tl);
        }
        if (contentObj == null) {
            return null;
        }
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Collection<?> mediaList : collectMediaLists(contentObj)) {
            for (Object media : mediaList) {
                if (media == null || (media instanceof String) || (media instanceof Number) || !seen.add(media)) {
                    continue;
                }
                if (!isVideoMediaItem(media, contentStyle)) {
                    continue;
                }
                int mediaType = extractMediaType(media);
                Object urlObj = readObjectField(media, "Url", "url");
                Object thumbObj = readObjectField(media, "Thumb", "thumb");
                String url = extractUrlString(urlObj);
                String thumbUrl = extractUrlString(thumbObj);
                List<String> directUrls = extractDirectHttpStrings(media);

                if (url == null || url.isEmpty() || !LongScreenshotRenderer.isVideoUrl(url)) {
                    for (String u : directUrls) {
                        if (LongScreenshotRenderer.isVideoUrl(u)) {
                            url = u;
                            break;
                        }
                    }
                    if (url == null || url.isEmpty() || !LongScreenshotRenderer.isVideoUrl(url)) {
                        for (String u : findUrlsInMediaObject(media, true)) {
                            if (LongScreenshotRenderer.isVideoUrl(u)) {
                                url = u;
                                break;
                            }
                        }
                    }
                }

                // Encrypted Moments videos can also be served from mmsns.qpic.cn without video URL keywords
                if ((url == null || url.isEmpty() || !LongScreenshotRenderer.isVideoUrl(url))
                        && (mediaType == 6 || contentStyle == 15)
                        && !directUrls.isEmpty()) {
                    for (String u : directUrls) {
                        if (!u.contains("/150")) {
                            url = u;
                            break;
                        }
                    }
                    if (url == null || url.isEmpty()) {
                        url = directUrls.get(0);
                    }
                }

                if (thumbUrl == null || thumbUrl.isEmpty() || LongScreenshotRenderer.isVideoUrl(thumbUrl)) {
                    for (String u : directUrls) {
                        if (!u.equals(url) && !LongScreenshotRenderer.isVideoUrl(u)) {
                            thumbUrl = u;
                            break;
                        }
                    }
                    if (thumbUrl == null || thumbUrl.isEmpty() || LongScreenshotRenderer.isVideoUrl(thumbUrl)) {
                        for (String u : findUrlsInMediaObject(media, false)) {
                            if (!u.equals(url)) {
                                thumbUrl = u;
                                break;
                            }
                        }
                    }
                }

                String mediaId = extractMediaId(media);
                List<String> tokenCandidates = extractTokenCandidates(media, urlObj, thumbObj, mediaId);
                String urlIdx = extractMediaIdx(media, urlObj, thumbObj);
                List<String> encKeyCandidates = extractEncKeyCandidates(media, urlObj, thumbObj, contentObj, tl);
                Number durNum = readNumberField(media, "videoDuration", "VideoDuration", "duration", "Duration");
                int durationSec = durNum != null ? Math.max(0, durNum.intValue()) : 0;

                if ((url != null && !url.isEmpty()) || (mediaId != null && !mediaId.isEmpty())) {
                    return new LongScreenshotRenderer.VideoSource(
                            url, thumbUrl, mediaId, tokenCandidates, urlIdx, encKeyCandidates, durationSec);
                }
            }
        }
        return null;
    }

    private static boolean hasOnlyVideoMedia(Object tl) {
        Object contentObj = readObjectField(tl, "ContentObj", "ContentObject", "contentObj");
        if (contentObj == null) {
            contentObj = findProtobufChildWithList(tl);
        }
        if (contentObj == null) {
            return false;
        }
        int contentStyle = extractContentStyle(tl);
        int totalMedia = 0;
        int videoMedia = 0;
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Collection<?> mediaList : collectMediaLists(contentObj)) {
            for (Object media : mediaList) {
                if (media == null || (media instanceof String) || (media instanceof Number) || !seen.add(media)) {
                    continue;
                }
                totalMedia++;
                if (isVideoMediaItem(media, contentStyle)) {
                    videoMedia++;
                }
            }
        }
        return totalMedia > 0 && videoMedia == totalMedia;
    }

    private static List<LongScreenshotRenderer.ImageSource> extractImageSources(Object tl) {
        List<LongScreenshotRenderer.ImageSource> list = new ArrayList<>();
        Object contentObj = readObjectField(tl, "ContentObj", "ContentObject", "contentObj");
        if (contentObj == null) {
            contentObj = findProtobufChildWithList(tl);
        }
        if (contentObj == null) {
            return list;
        }

        Number styleNum = readNumberField(contentObj, "ContentStyle", "contentStyle", "Style", "style");
        int contentStyle = styleNum != null ? styleNum.intValue() : extractContentStyle(tl);
        if (isNonPhotoContentStyle(contentStyle)) {
            return list;
        }

        List<Collection<?>> candidateLists = collectMediaLists(contentObj);

        Set<Object> seenMedia = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<String> seenKeys = new LinkedHashSet<>();
        for (Collection<?> mediaList : candidateLists) {
            for (Object media : mediaList) {
                if (media == null || !seenMedia.add(media)) {
                    continue;
                }
                if (media instanceof String || media instanceof Number) {
                    continue;
                }

                if (isVideoMediaItem(media, contentStyle)) {
                    continue;
                }

                String mediaId = extractMediaId(media);
                Object urlObj = readObjectField(media, "Url", "url");
                Object thumbObj = readObjectField(media, "Thumb", "thumb");

                String url = extractUrlString(urlObj);
                if (LongScreenshotRenderer.isVideoUrl(url)) {
                    url = null;
                }
                String thumbUrl = extractUrlString(thumbObj);
                if (LongScreenshotRenderer.isVideoUrl(thumbUrl)) {
                    thumbUrl = null;
                }

                if ((url == null || url.isEmpty()) || (thumbUrl == null || thumbUrl.isEmpty())) {
                    List<String> urls = findUrlsInMediaObject(media);
                    for (String u : urls) {
                        if (u.contains("/150")) {
                            if (thumbUrl == null || thumbUrl.isEmpty()) {
                                thumbUrl = u;
                            }
                        } else if (url == null || url.isEmpty()) {
                            url = u;
                        } else if (thumbUrl == null || thumbUrl.isEmpty()) {
                            thumbUrl = u;
                        }
                    }
                }

                if ((url == null || url.isEmpty()) && thumbUrl != null && thumbUrl.contains("qpic.cn")) {
                    if (thumbUrl.endsWith("/150")) {
                        url = thumbUrl.substring(0, thumbUrl.length() - 4) + "/0";
                    } else {
                        int qIdx = thumbUrl.indexOf("/150?");
                        if (qIdx >= 0) {
                            url = thumbUrl.substring(0, qIdx) + "/0" + thumbUrl.substring(qIdx + 4);
                        }
                    }
                }

                boolean hasId = mediaId != null && !mediaId.isEmpty();
                boolean hasUrl = url != null && !url.isEmpty();
                boolean hasThumb = thumbUrl != null && !thumbUrl.isEmpty();
                if (!hasUrl && !hasThumb) {
                    continue;
                }

                String dedupId = hasId ? ("id:" + mediaId) : null;
                String baseUrl = hasUrl ? normalizeMediaBaseUrl(url) : normalizeMediaBaseUrl(thumbUrl);
                String dedupUrl = (baseUrl != null && !baseUrl.isEmpty()) ? ("url:" + baseUrl) : null;
                if ((dedupId != null && seenKeys.contains(dedupId))
                        || (dedupUrl != null && seenKeys.contains(dedupUrl))) {
                    continue;
                }
                if (dedupId != null) seenKeys.add(dedupId);
                if (dedupUrl != null) seenKeys.add(dedupUrl);

                List<String> tokenCandidates = extractTokenCandidates(media, urlObj, thumbObj, mediaId);
                String urlIdx = extractMediaIdx(media, urlObj, thumbObj);
                List<String> encKeyCandidates = extractEncKeyCandidates(media, urlObj, thumbObj, contentObj, tl);

                list.add(new LongScreenshotRenderer.ImageSource(
                        url, thumbUrl, mediaId, tokenCandidates, urlIdx, encKeyCandidates, null, false));
            }
        }
        return list;
    }

    private static String normalizeMediaBaseUrl(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int q = raw.indexOf('?');
        String s = q >= 0 ? raw.substring(0, q) : raw;
        if (s.endsWith("/150")) {
            s = s.substring(0, s.length() - 4) + "/0";
        }
        if (s.startsWith("http://")) {
            s = "https://" + s.substring("http://".length());
        }
        return s;
    }

    private static List<String> extractTokenCandidates(
            Object media,
            Object urlObj,
            Object thumbObj,
            String mediaId) {
        Set<String> longTokens = new LinkedHashSet<>();
        Set<String> mediumTokens = new LinkedHashSet<>();

        addNamedTokens(media, longTokens);
        addNamedTokens(urlObj, longTokens);
        addNamedTokens(thumbObj, longTokens);

        scanCandidateTokenStrings(media, mediaId, longTokens, mediumTokens);
        scanCandidateTokenStrings(urlObj, mediaId, longTokens, mediumTokens);
        scanCandidateTokenStrings(thumbObj, mediaId, longTokens, mediumTokens);

        List<String> result = new ArrayList<>(MAX_TOKEN_CANDIDATES);
        for (String t : longTokens) {
            if (result.size() >= MAX_TOKEN_CANDIDATES) break;
            result.add(t);
        }
        for (String t : mediumTokens) {
            if (result.size() >= MAX_TOKEN_CANDIDATES) break;
            if (!result.contains(t)) {
                result.add(t);
            }
        }
        return result;
    }

    private static void addNamedTokens(Object obj, Set<String> out) {
        if (obj == null) {
            return;
        }
        String[] names = new String[] { "Token", "token", "urlToken", "thumbToken" };
        for (String n : names) {
            String val = readStringField(obj, n);
            if (val != null && !val.isEmpty() && !val.startsWith("http")) {
                out.add(val);
            }
        }
    }

    private static void scanCandidateTokenStrings(
            Object obj,
            String mediaId,
            Set<String> longTokens,
            Set<String> mediumTokens) {
        if (obj == null || obj instanceof String) {
            return;
        }
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class && !cls.getName().startsWith("android.")) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType() != String.class) {
                    continue;
                }
                String fieldLower = f.getName().toLowerCase(Locale.US);
                if (fieldLower.contains("live") || fieldLower.contains("md5")) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (!(v instanceof String)) {
                        continue;
                    }
                    String s = (String) v;
                    if (s.length() < 16 || s.length() > 240) {
                        continue;
                    }
                    if (s.startsWith("http") || s.equals(mediaId) || s.matches("\\d+")) {
                        continue;
                    }
                    if (!s.matches("[A-Za-z0-9_+/=-]+")) {
                        continue;
                    }
                    if (s.length() >= 50) {
                        longTokens.add(s);
                    } else {
                        mediumTokens.add(s);
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
    }

    private static boolean isHex32(String s) {
        if (s.length() != 32) {
            return false;
        }
        for (int i = 0; i < 32; i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    private static List<String> extractEncKeyCandidates(
            Object media,
            Object urlObj,
            Object thumbObj,
            Object contentObj,
            Object tl) {
        Set<String> keys = new LinkedHashSet<>();
        addNamedEncKeys(media, keys);
        addNamedEncKeys(urlObj, keys);
        addNamedEncKeys(thumbObj, keys);
        addNamedEncKeys(contentObj, keys);
        addNamedEncKeys(tl, keys);
        scanEncKeyFields(media, extractMediaId(media), 1, keys);
        return new ArrayList<>(keys);
    }

    private static void addNamedEncKeys(Object obj, Set<String> out) {
        if (obj == null) {
            return;
        }
        String[] names = new String[] {
                "encKey", "EncKey", "enc_key", "key", "Key", "decodeKey", "DecodeKey"
        };
        for (String n : names) {
            Object val = readObjectField(obj, n);
            addIfValidEncKey(val, out, false);
        }
    }

    private static void scanEncKeyFields(Object obj, String mediaId, int depth, Set<String> out) {
        if (obj == null || obj instanceof String || obj instanceof Number) {
            return;
        }
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class && !cls.getName().startsWith("android.")) {
            for (Field f : cls.getDeclaredFields()) {
                String fn = f.getName().toLowerCase(Locale.US);
                if (fn.contains("id") || fn.contains("time") || fn.contains("size")
                        || fn.contains("width") || fn.contains("height")
                        || fn.contains("live") || fn.contains("type") || fn.contains("idx")) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v == null) {
                        continue;
                    }
                    if (v instanceof String) {
                        String s = ((String) v).trim();
                        if (!s.equals(mediaId)) {
                            addIfValidEncKey(s, out, true);
                        }
                    } else if (v instanceof Long || f.getType() == long.class) {
                        addIfValidEncKey(v, out, true);
                    } else if (depth > 0 && !f.getType().isPrimitive()) {
                        scanEncKeyFields(v, mediaId, depth - 1, out);
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
    }

    private static void addIfValidEncKey(Object val, Set<String> out, boolean strict) {
        long minThreshold = strict ? 10_000L : 1L;
        int minLen = strict ? 5 : 1;
        if (val instanceof Number) {
            long num = ((Number) val).longValue();
            if (num != 0L && (!strict || num < 0L || num >= minThreshold)) {
                out.add(Long.toUnsignedString(num));
            }
        } else if (val instanceof String) {
            String s = ((String) val).trim();
            if (s.length() >= minLen && s.length() <= 20 && s.matches("\\d+") && !"0".equals(s)) {
                try {
                    long parsed = Long.parseUnsignedLong(s);
                    if (parsed != 0L && (!strict || parsed < 0L || parsed >= minThreshold)) {
                        out.add(s);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String extractMediaIdx(Object media, Object urlObj, Object thumbObj) {
        String idx = readStringOrNumberField(media, "EncIdx", "encIdx", "idx");
        if (idx == null || idx.isEmpty()) {
            idx = readStringOrNumberField(urlObj, "EncIdx", "encIdx", "idx");
        }
        if (idx == null || idx.isEmpty()) {
            idx = readStringOrNumberField(thumbObj, "EncIdx", "encIdx", "idx");
        }
        return idx;
    }

    private static String extractMediaId(Object media) {
        String id = readStringField(media, "Id", "id", "d");
        if (id != null && !id.isEmpty() && !id.startsWith("http")) {
            return id;
        }
        Class<?> cls = media.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType() == String.class) {
                    String fn = f.getName().toLowerCase(Locale.US);
                    if (fn.contains("live") || fn.contains("token") || fn.contains("md5")) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object v = f.get(media);
                        if (v instanceof String) {
                            String s = (String) v;
                            if (s.length() >= 6 && s.length() <= 40
                                    && !s.startsWith("http") && s.matches("[A-Za-z0-9_.-]+")) {
                                return s;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static String extractUrlString(Object urlObj) {
        if (urlObj == null) {
            return null;
        }
        if (urlObj instanceof String) {
            return (String) urlObj;
        }
        String direct = readStringField(urlObj, "Url", "url");
        if (direct != null && direct.startsWith("http")) {
            return direct;
        }
        Class<?> cls = urlObj.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType() == String.class) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(urlObj);
                        if (v instanceof String && ((String) v).startsWith("http")) {
                            return (String) v;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static List<String> findUrlsInMediaObject(Object media) {
        return findUrlsInMediaObject(media, false);
    }

    private static List<String> findUrlsInMediaObject(Object media, boolean includeVideoUrls) {
        List<String> urls = new ArrayList<>();
        Class<?> cls = media.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                if (f.getName().toLowerCase(Locale.US).contains("live")) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(media);
                    if (v == null) {
                        continue;
                    }
                    String u = extractUrlString(v);
                    if (u != null && u.startsWith("http")
                            && (includeVideoUrls || !LongScreenshotRenderer.isVideoUrl(u))
                            && !urls.contains(u)) {
                        urls.add(u);
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return urls;
    }

    private static Object findProtobufChildWithList(Object tl) {
        Class<?> cls = tl.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive() || f.getType() == String.class) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(tl);
                    if (val != null) {
                        List<Collection<?>> found = new ArrayList<>();
                        collectAllNonEmptyCollections(val, found);
                        if (!found.isEmpty()) {
                            return val;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static void collectAllNonEmptyCollections(Object obj, List<Collection<?>> out) {
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (Collection.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object val = f.get(obj);
                        if (val instanceof Collection && !((Collection<?>) val).isEmpty()) {
                            Collection<?> col = (Collection<?>) val;
                            if (!out.contains(col)) {
                                out.add(col);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            cls = cls.getSuperclass();
        }
    }

    private static void collectCollectionsFromChildren(Object obj, List<Collection<?>> out) {
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive() || f.getType() == String.class) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object child = f.get(obj);
                    if (child != null && child != obj) {
                        collectAllNonEmptyCollections(child, out);
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
    }

    private static View findMomentRowContainer(View anchorView) {
        if (anchorView == null) {
            return null;
        }
        String anchorName = anchorView.getClass().getName();
        if (anchorView instanceof AbsListView
                || anchorView instanceof ScrollView
                || anchorName.contains("RecyclerView")
                || anchorView.getId() == android.R.id.content
                || anchorName.contains("DecorView")) {
            return null;
        }
        View current = anchorView;
        for (int i = 0; i < 24; i++) {
            ViewParent parent = current.getParent();
            if (!(parent instanceof View)) {
                break;
            }
            View pView = (View) parent;
            String pName = pView.getClass().getName();
            if (pView instanceof AbsListView
                    || pView instanceof ScrollView
                    || pName.contains("RecyclerView")) {
                return current;
            }
            if (pView.getId() == android.R.id.content || pName.contains("DecorView")) {
                break;
            }
            current = pView;
        }
        return null;
    }

    private static void collectCaptionTexts(View view, List<String> out) {
        if (view == null || view.getVisibility() != View.VISIBLE || isExcludedSnsSubtree(view)) {
            return;
        }
        if (view instanceof TextView) {
            CharSequence cs = ((TextView) view).getText();
            if (cs != null) {
                String s = cs.toString().trim();
                if (s.length() >= 2
                        && !s.matches("^\\d{4}年.*|^\\d+分钟前$|^\\d+小时前$|^\\d+天前$|^刚刚$|^昨天.*")
                        && !out.contains(s)) {
                    out.add(s);
                }
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectCaptionTexts(vg.getChildAt(i), out);
            }
        }
    }

    private static void collectTexts(View view, List<String> out) {
        if (view instanceof TextView && view.getVisibility() == View.VISIBLE) {
            CharSequence cs = ((TextView) view).getText();
            if (cs != null) {
                String s = cs.toString().trim();
                if (!s.isEmpty() && !out.contains(s)) {
                    out.add(s);
                }
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectTexts(vg.getChildAt(i), out);
            }
        }
    }

    private static String pickCaptionFromContainer(View container) {
        List<String> texts = new ArrayList<>();
        collectTexts(container, texts);
        String best = "";
        for (String t : texts) {
            if (t.length() > best.length() && !t.matches("^\\d{4}年.*|^\\d+分钟前$|^刚刚$|^昨天.*")) {
                best = t;
            }
        }
        return best;
    }

    private static final class ExtractedBitmap {
        final Bitmap bitmap;
        final boolean owned;

        ExtractedBitmap(Bitmap bitmap, boolean owned) {
            this.bitmap = bitmap;
            this.owned = owned;
        }
    }

    private static void attachFallbackBitmaps(
            Activity activity,
            View anchorView,
            LongScreenshotRenderer.MomentData data,
            float density) {
        if (data == null || !data.hasImages()) {
            return;
        }
        View container = resolvePhotoSearchRoot(activity, anchorView);
        if (container == null) {
            return;
        }
        List<ExtractedBitmap> extracted = collectMomentPhotoBitmaps(container, density);
        if (extracted.isEmpty()
                && activity != null
                && activity.getClass().getName().endsWith("SnsCommentDetailUI")
                && activity.getWindow() != null
                && container != activity.getWindow().getDecorView()) {
            extracted = collectMomentPhotoBitmaps(activity.getWindow().getDecorView(), density);
        }

        // Only attach fallback bitmaps when count is consistent with this Moment (never cross-contaminate).
        if (extracted.size() > data.images.size() + 1) {
            for (ExtractedBitmap eb : extracted) {
                if (eb != null && eb.owned && eb.bitmap != null && !eb.bitmap.isRecycled()) {
                    eb.bitmap.recycle();
                }
            }
            return;
        }

        for (int i = 0; i < data.images.size() && i < extracted.size(); i++) {
            LongScreenshotRenderer.ImageSource src = data.images.get(i);
            ExtractedBitmap eb = extracted.get(i);
            if (src.fallbackBitmap == null && eb != null && eb.bitmap != null && !eb.bitmap.isRecycled()) {
                src.fallbackBitmap = eb.bitmap;
                src.ownsFallbackBitmap = eb.owned;
            } else if (eb != null && eb.owned && eb.bitmap != null && !eb.bitmap.isRecycled()) {
                eb.bitmap.recycle();
            }
        }
        for (int i = data.images.size(); i < extracted.size(); i++) {
            ExtractedBitmap eb = extracted.get(i);
            if (eb != null && eb.owned && eb.bitmap != null && !eb.bitmap.isRecycled()) {
                eb.bitmap.recycle();
            }
        }
    }

    private static List<LongScreenshotRenderer.ImageSource> collectMomentPhotoSources(View root, float density) {
        List<ExtractedBitmap> bitmaps = collectMomentPhotoBitmaps(root, density);
        List<LongScreenshotRenderer.ImageSource> out = new ArrayList<>(bitmaps.size());
        for (ExtractedBitmap eb : bitmaps) {
            if (eb != null && eb.bitmap != null && !eb.bitmap.isRecycled()) {
                out.add(new LongScreenshotRenderer.ImageSource(null, null, null, eb.bitmap, eb.owned));
            }
        }
        return out;
    }

    private static String findLocalVideoPathInRow(View rowContainer) {
        if (rowContainer == null) {
            return null;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        return scanRowForLocalVideoPath(rowContainer, visited);
    }

    private static String scanRowForLocalVideoPath(View view, Set<Object> visited) {
        if (view == null || view.getVisibility() != View.VISIBLE || isExcludedSnsSubtree(view)) {
            return null;
        }
        String clsLower = view.getClass().getName().toLowerCase(Locale.US);
        boolean isVideoCandidate = (view instanceof TextureView)
                || clsLower.contains("video")
                || clsLower.contains("sight")
                || clsLower.contains("player")
                || clsLower.contains("media");
        if (isVideoCandidate) {
            String p = extractLocalVideoPathFromObject(view, 2, visited);
            if (p != null) {
                return p;
            }
            ViewParent parent = view.getParent();
            if (parent instanceof View) {
                p = extractLocalVideoPathFromObject(parent, 2, visited);
                if (p != null) {
                    return p;
                }
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            int count = Math.min(vg.getChildCount(), 32);
            for (int i = 0; i < count; i++) {
                String p = scanRowForLocalVideoPath(vg.getChildAt(i), visited);
                if (p != null) {
                    return p;
                }
            }
        }
        return null;
    }

    private static String extractLocalVideoPathFromObject(Object obj, int depth, Set<Object> visited) {
        if (obj == null || depth < 0 || visited.size() > 32 || !visited.add(obj)) {
            return null;
        }
        Class<?> cls = obj.getClass();
        while (cls != null && cls != View.class && cls != Object.class) {
            if (isFrameworkClass(cls.getName())) {
                break;
            }
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive() || Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null) {
                        continue;
                    }
                    if (val instanceof String) {
                        String s = (String) val;
                        if (isReadableCachedVideoPath(s)) {
                            return s;
                        }
                    } else if (depth > 0 && !isUiOrSystemObject(val)) {
                        String sub = extractLocalVideoPathFromObject(val, depth - 1, visited);
                        if (sub != null) {
                            return sub;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static boolean isReadableCachedVideoPath(String s) {
        if (s == null || s.length() <= 12 || !s.startsWith("/")) {
            return false;
        }
        String lower = s.toLowerCase(Locale.US);
        if (!(lower.endsWith(".mp4") || lower.contains("/micromsg/") || lower.contains("/sns/"))) {
            return false;
        }
        int slash = s.lastIndexOf('/');
        String fileName = slash >= 0 ? s.substring(slash + 1) : s;
        if (fileName.startsWith("snst_") || fileName.startsWith("snsb_")
                || fileName.startsWith("snsu_") || fileName.startsWith("snsbl_")) {
            return false;
        }
        try {
            File f = new File(s);
            return f.isFile() && f.canRead() && f.length() > 16384;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isPureVideoRow(View root, float density) {
        if (root == null) {
            return false;
        }
        int minSizePx = Math.max(80, Math.round(64 * density));
        int[] counts = new int[2]; // [0] = non-video photo count, [1] = has video indicator (1/0)
        scanVideoVsPhotoViews(root, minSizePx, counts);
        return counts[1] > 0 && counts[0] <= 1;
    }

    private static void scanVideoVsPhotoViews(View view, int minSizePx, int[] counts) {
        if (view == null || view.getVisibility() != View.VISIBLE || isExcludedSnsSubtree(view)) {
            return;
        }
        String clsLower = view.getClass().getName().toLowerCase(Locale.US);
        if (view instanceof TextureView
                || clsLower.contains("video")
                || clsLower.contains("sight")
                || clsLower.contains("player")
                || clsLower.contains("finder")
                || clsLower.contains("playicon")
                || clsLower.contains("snsvideo")) {
            counts[1] = 1;
        } else if (!isAvatarView(view) && view.getWidth() >= minSizePx && view.getHeight() >= minSizePx) {
            if (view instanceof ImageView) {
                if (!clsLower.contains("play") && !clsLower.contains("icon")) {
                    counts[0]++;
                }
            } else if (!(view instanceof ViewGroup) && !(view instanceof TextView)
                    && hasDrawableOrPhotoClass(view)) {
                counts[0]++;
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                scanVideoVsPhotoViews(vg.getChildAt(i), minSizePx, counts);
            }
        }
    }

    private static List<ExtractedBitmap> collectMomentPhotoBitmaps(View root, float density) {
        int minSizePx = Math.max(80, Math.round(64 * density));
        List<View> photoCandidates = new ArrayList<>();
        List<View> textureCandidates = new ArrayList<>();
        collectCandidateViews(root, minSizePx, photoCandidates, textureCandidates);

        List<ExtractedBitmap> result = new ArrayList<>();
        Set<Bitmap> seenBitmaps = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<ViewParent> parentsWithPhoto = Collections.newSetFromMap(new IdentityHashMap<>());

        for (View pv : photoCandidates) {
            ExtractedBitmap eb = extractBitmapFromView(pv);
            if (eb != null && eb.bitmap != null && !eb.bitmap.isRecycled()
                    && eb.bitmap.getWidth() >= 80 && eb.bitmap.getHeight() >= 80) {
                if (seenBitmaps.add(eb.bitmap)) {
                    result.add(eb);
                    if (pv.getParent() != null) {
                        parentsWithPhoto.add(pv.getParent());
                    }
                } else if (eb.owned) {
                    eb.bitmap.recycle();
                }
            }
        }

        for (View tv : textureCandidates) {
            if (tv.getParent() != null && parentsWithPhoto.contains(tv.getParent())) {
                continue;
            }
            ExtractedBitmap eb = extractBitmapFromView(tv);
            if (eb != null && eb.bitmap != null && !eb.bitmap.isRecycled()
                    && eb.bitmap.getWidth() >= 80 && eb.bitmap.getHeight() >= 80) {
                if (seenBitmaps.add(eb.bitmap)) {
                    result.add(eb);
                } else if (eb.owned) {
                    eb.bitmap.recycle();
                }
            }
        }
        return result;
    }

    private static void collectCandidateViews(
            View view,
            int minSizePx,
            List<View> photoOut,
            List<View> textureOut) {
        if (view == null || view.getVisibility() != View.VISIBLE || isExcludedSnsSubtree(view)) {
            return;
        }
        if (!isAvatarView(view) && view.getWidth() >= minSizePx && view.getHeight() >= minSizePx) {
            if (view instanceof ImageView) {
                photoOut.add(view);
            } else if (view instanceof TextureView) {
                textureOut.add(view);
            } else if (!(view instanceof ViewGroup) && !(view instanceof TextView)
                    && hasDrawableOrPhotoClass(view)) {
                photoOut.add(view);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) view;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectCandidateViews(vg.getChildAt(i), minSizePx, photoOut, textureOut);
            }
        }
    }

    private static boolean hasDrawableOrPhotoClass(View view) {
        if (findZeroArgDrawableMethod(view.getClass()) != null) {
            return true;
        }
        Class<?> cls = view.getClass();
        while (cls != null && cls != View.class && cls != Object.class) {
            String name = cls.getName().toLowerCase(Locale.US);
            if (name.contains("avatar") || name.contains("head") || name.contains("button")) {
                return false;
            }
            if (name.contains("imageview") || name.contains("pictureview")
                    || name.contains("photo") || name.contains("sns") || name.contains("mask")) {
                return true;
            }
            cls = cls.getSuperclass();
        }
        return false;
    }

    private static Method findZeroArgDrawableMethod(Class<?> startClass) {
        Class<?> cls = startClass;
        while (cls != null && cls != View.class && cls != Object.class) {
            try {
                Method m = cls.getDeclaredMethod("getDrawable");
                if (Drawable.class.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable ignored) {
                break;
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static boolean isExcludedSnsSubtree(View view) {
        String clsName = view.getClass().getName().toLowerCase(Locale.US);
        return clsName.contains("snsheader")
                || clsName.contains("cover")
                || clsName.contains("avatar")
                || clsName.contains("headimg")
                || clsName.contains("likelist")
                || clsName.contains("commentlist");
    }

    private static boolean isAvatarView(View view) {
        String clsName = view.getClass().getName().toLowerCase(Locale.US);
        return clsName.contains("avatar")
                || clsName.contains("head")
                || clsName.contains("snsheader")
                || clsName.contains("cover");
    }

    private static ExtractedBitmap extractBitmapFromView(View view) {
        if (view instanceof TextureView) {
            try {
                TextureView tv = (TextureView) view;
                if (tv.isAvailable()) {
                    Bitmap b = tv.getBitmap();
                    if (b != null && !b.isRecycled()) {
                        return new ExtractedBitmap(b, true);
                    }
                }
            } catch (Throwable ignored) {
            }
            return null;
        }

        Drawable d = null;
        if (view instanceof ImageView) {
            d = ((ImageView) view).getDrawable();
        } else {
            Method getDrawable = findZeroArgDrawableMethod(view.getClass());
            if (getDrawable != null) {
                try {
                    Object res = getDrawable.invoke(view);
                    if (res instanceof Drawable) {
                        d = (Drawable) res;
                    }
                } catch (Throwable ignored) {
                }
            }
        }

        if (d != null) {
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && !b.isRecycled()) {
                    return new ExtractedBitmap(b, false);
                }
            }

            Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            Bitmap reflected = extractBitmapFromDrawableObject(d, 2, visited);
            if (reflected != null && !reflected.isRecycled()) {
                return new ExtractedBitmap(reflected, false);
            }

            try {
                int w = d.getIntrinsicWidth() > 0 ? d.getIntrinsicWidth() : view.getWidth();
                int h = d.getIntrinsicHeight() > 0 ? d.getIntrinsicHeight() : view.getHeight();
                if (w > 0 && h > 0) {
                    if (w > 1440 || h > 1440) {
                        float scale = 1440f / Math.max(w, h);
                        w = Math.max(1, Math.round(w * scale));
                        h = Math.max(1, Math.round(h * scale));
                    }
                    Bitmap canvasBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Rect oldBounds = new Rect(d.getBounds());
                    d.setBounds(0, 0, w, h);
                    d.draw(new Canvas(canvasBmp));
                    d.setBounds(oldBounds);
                    return new ExtractedBitmap(canvasBmp, true);
                }
            } catch (Throwable ignored) {
            }
        }

        // Reflect directly on custom photo View (e.g. QPictureView holding com.tencent.mm.memory.n)
        Set<Object> visitedView = Collections.newSetFromMap(new IdentityHashMap<>());
        visitedView.add(view);
        Bitmap directFromView = extractBitmapFromDrawableObject(view, 2, visitedView);
        if (directFromView != null && !directFromView.isRecycled()) {
            return new ExtractedBitmap(directFromView, false);
        }

        // Last resort: draw the photo View itself onto an offscreen Canvas
        try {
            int vw = view.getWidth();
            int vh = view.getHeight();
            if (vw > 0 && vh > 0) {
                float scale = 1f;
                int dstW = vw;
                int dstH = vh;
                if (vw > 1440 || vh > 1440) {
                    scale = 1440f / Math.max(vw, vh);
                    dstW = Math.max(1, Math.round(vw * scale));
                    dstH = Math.max(1, Math.round(vh * scale));
                }
                Bitmap viewBmp = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888);
                Canvas canvas = new Canvas(viewBmp);
                if (scale != 1f) {
                    canvas.scale(scale, scale);
                }
                view.draw(canvas);
                return new ExtractedBitmap(viewBmp, true);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Bitmap extractBitmapFromDrawableObject(Object obj, int depth, Set<Object> visited) {
        if (obj == null || depth < 0) {
            return null;
        }
        if (obj instanceof Bitmap) {
            Bitmap b = (Bitmap) obj;
            return b.isRecycled() ? null : b;
        }

        String name = obj.getClass().getName();
        if (name.startsWith("java.") || name.startsWith("android.")) {
            if (!(obj instanceof View)) {
                return null;
            }
        }

        Class<?> cls = obj.getClass();
        while (cls != null && cls != View.class && cls != Object.class && !cls.getName().startsWith("android.")) {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == Bitmap.class) {
                    try {
                        m.setAccessible(true);
                        Object res = m.invoke(obj);
                        if (res instanceof Bitmap && !((Bitmap) res).isRecycled()) {
                            return (Bitmap) res;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType() == Bitmap.class) {
                    try {
                        f.setAccessible(true);
                        Object val = f.get(obj);
                        if (val instanceof Bitmap && !((Bitmap) val).isRecycled()) {
                            return (Bitmap) val;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (depth > 0) {
                for (Field f : cls.getDeclaredFields()) {
                    Class<?> ft = f.getType();
                    if (ft.isPrimitive() || ft == String.class || ft == Bitmap.class
                            || View.class.isAssignableFrom(ft)
                            || ViewParent.class.isAssignableFrom(ft)
                            || Context.class.isAssignableFrom(ft)
                            || Drawable.Callback.class.isAssignableFrom(ft)) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object val = f.get(obj);
                        if (val != null && !(val instanceof View) && !(val instanceof ViewParent)
                                && !(val instanceof Context) && visited.add(val)) {
                            Bitmap nested = extractBitmapFromDrawableObject(val, depth - 1, visited);
                            if (nested != null) {
                                return nested;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    static Activity findActivityFromObject(Object obj) {
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val instanceof Context) {
                        Activity act = unwrapActivity((Context) val);
                        if (act != null) return act;
                    } else if (val instanceof View) {
                        Activity act = unwrapActivity(((View) val).getContext());
                        if (act != null) return act;
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    static Activity unwrapActivity(Context ctx) {
        Context cur = ctx;
        for (int i = 0; i < 8 && cur != null; i++) {
            if (cur instanceof Activity) {
                return (Activity) cur;
            }
            if (cur instanceof ContextWrapper) {
                cur = ((ContextWrapper) cur).getBaseContext();
            } else {
                break;
            }
        }
        return null;
    }

    static Menu findMenuFieldValue(Object obj) {
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val instanceof Menu) {
                        return (Menu) val;
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    static View findAnchorView(Activity activity, Object popupMenu) {
        View decorRoot = activity != null && activity.getWindow() != null
                ? activity.getWindow().getDecorView().getRootView()
                : null;
        List<View> candidates = new ArrayList<>();
        collectViewFieldValues(popupMenu, candidates, 1);

        if (decorRoot != null) {
            for (View v : candidates) {
                if (v != decorRoot && v.getRootView() == decorRoot) {
                    return v;
                }
            }
            for (View v : candidates) {
                if (v != decorRoot && v.getWindowToken() != null
                        && v.getWindowToken() == decorRoot.getWindowToken()) {
                    return v;
                }
            }
        }
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    private static void collectViewFieldValues(Object obj, List<View> out, int depth) {
        if (obj == null) {
            return;
        }
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val instanceof View) {
                        View v = (View) val;
                        if (!out.contains(v)) {
                            out.add(v);
                        }
                    } else if (depth > 0 && val != null
                            && val.getClass().getName().startsWith("com.tencent.mm")) {
                        collectViewFieldValues(val, out, depth - 1);
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
    }

    static final class FieldHolder {
        final Object owner;
        final Field field;

        FieldHolder(Object owner, Field field) {
            this.owner = owner;
            this.field = field;
        }
    }

    static FieldHolder findMenuListenerHolder(Object popupMenu) {
        Field direct = findMenuListenerFieldOnObject(popupMenu);
        if (direct != null) {
            return new FieldHolder(popupMenu, direct);
        }
        Class<?> cls = popupMenu.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object child = f.get(popupMenu);
                    if (child != null && !isFrameworkClass(child.getClass().getName())) {
                        Field nested = findMenuListenerFieldOnObject(child);
                        if (nested != null) {
                            return new FieldHolder(child, nested);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    private static Field findMenuListenerFieldOnObject(Object target) {
        Class<?> cls = target.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                Class<?> ft = f.getType();
                if (ft.isInterface() && isTwoArgMenuSelectInterface(ft)) {
                    f.setAccessible(true);
                    return f;
                }
            }
            cls = cls.getSuperclass();
        }
        cls = target.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                if (f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(target);
                    if (val != null) {
                        for (Class<?> iface : val.getClass().getInterfaces()) {
                            if (isTwoArgMenuSelectInterface(iface)) {
                                return f;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
        return null;
    }

    static boolean isTwoArgMenuSelectInterface(Class<?> iface) {
        for (Method m : iface.getMethods()) {
            if (m.getDeclaringClass() == Object.class) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 2 && params[0] == MenuItem.class && params[1] == int.class) {
                return true;
            }
        }
        return false;
    }

    static void dismissPopupWindows(Object root) {
        if (root == null) {
            return;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Object> queue = new ArrayDeque<>();
        queue.push(root);
        visited.add(root);

        int steps = 0;
        while (!queue.isEmpty() && steps < 64) {
            steps++;
            Object cur = queue.pop();
            if (cur instanceof PopupWindow) {
                PopupWindow pw = (PopupWindow) cur;
                if (pw.isShowing()) {
                    try {
                        pw.dismiss();
                    } catch (Throwable ignored) {
                    }
                }
                continue;
            }
            Class<?> cls = cur.getClass();
            String name = cls.getName();
            if (name.startsWith("java.") || name.startsWith("android.content.") || name.startsWith("android.app.")) {
                continue;
            }
            while (cls != null && cls != Object.class) {
                for (Field f : cls.getDeclaredFields()) {
                    if (f.getType().isPrimitive()) {
                        continue;
                    }
                    try {
                        f.setAccessible(true);
                        Object val = f.get(cur);
                        if (val != null && visited.add(val)) {
                            if (val instanceof PopupWindow || !isFrameworkClass(val.getClass().getName())) {
                                queue.push(val);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
                cls = cls.getSuperclass();
            }
        }
    }

    private static Object readObjectField(Object obj, String... names) {
        if (obj == null) {
            return null;
        }
        for (String name : names) {
            Class<?> cls = obj.getClass();
            while (cls != null && cls != Object.class) {
                try {
                    Field f = cls.getDeclaredField(name);
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val != null) {
                        return val;
                    }
                } catch (NoSuchFieldException ignored) {
                } catch (Throwable ignored) {
                    break;
                }
                cls = cls.getSuperclass();
            }
        }
        return null;
    }

    private static String readStringField(Object obj, String... names) {
        Object val = readObjectField(obj, names);
        return val instanceof String ? (String) val : null;
    }

    private static String readStringOrNumberField(Object obj, String... names) {
        Object val = readObjectField(obj, names);
        if (val instanceof String) {
            return (String) val;
        }
        if (val instanceof Number) {
            return String.valueOf(((Number) val).longValue());
        }
        return null;
    }

    private static Number readNumberField(Object obj, String... names) {
        Object val = readObjectField(obj, names);
        return val instanceof Number ? (Number) val : null;
    }

    private static Collection<?> readListField(Object obj, String... names) {
        Object val = readObjectField(obj, names);
        return val instanceof Collection ? (Collection<?>) val : null;
    }

    boolean isInstalled() {
        return installed;
    }

    boolean isEnabled() {
        return longShotEnabled || videoForwardEnabled;
    }

    boolean isLongShotEnabled() {
        return longShotEnabled;
    }

    void setLongShotEnabled(boolean enabled) {
        this.longShotEnabled = enabled;
    }

    boolean isVideoForwardEnabled() {
        return videoForwardEnabled;
    }

    void setVideoForwardEnabled(boolean enabled) {
        this.videoForwardEnabled = enabled;
    }

    void setEnabled(boolean enabled) {
        this.longShotEnabled = enabled;
    }

    String getStatusSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("朋友圈增强：").append(statusDesc)
                .append("（长截图：").append(longShotEnabled ? "开启" : "关闭")
                .append("，视频转发：").append(videoForwardEnabled ? "开启" : "关闭")
                .append("）");
        if (lastWrapError != null && !lastWrapError.isEmpty()) {
            sb.append("\n菜单异常：").append(lastWrapError);
        }
        sb.append("\n最近长截图：").append(LongScreenshotRenderer.getLastRenderSummary());
        sb.append("\n最近长按识别：").append(lastMenuDiag);
        return sb.toString();
    }

    String getSanitizedStatusSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("朋友圈增强：").append(statusDesc)
                .append("（长截图：").append(longShotEnabled ? "开启" : "关闭")
                .append("，视频转发：").append(videoForwardEnabled ? "开启" : "关闭")
                .append("）");
        if (lastWrapError != null && !lastWrapError.isEmpty()) {
            sb.append("\n菜单异常：").append(lastWrapError);
        }
        sb.append("\n最近长按识别：").append(lastMenuDiag);
        return sb.toString();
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
        byLocalId.clear();
        bySnsId.clear();
        byText.clear();
        synchronized (seenTimelines) {
            seenTimelines.clear();
        }
        lastLongPressedView = new WeakReference<>(null);
        lastLongPressedActivity = new WeakReference<>(null);
        lastLongPressTimeMs = 0L;
        lastRawMoment = null;
        snsGetTimelineMethod = null;
        snsGetLocalIdMethod = null;
        snsSystemRowidField = null;
        snsLocalIdField = null;
        snsIdField = null;
        tlIdField = null;
        tlContentDescField = null;
        lastWrapError = "";
        lastMenuDiag = "暂无";
        statusDesc = "未初始化";
    }
}
