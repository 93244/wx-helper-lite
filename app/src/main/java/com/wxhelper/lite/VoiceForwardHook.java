package com.wxhelper.lite;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.SparseArray;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.AdapterView;
import android.widget.Toast;

import org.luckypray.dexkit.query.enums.StringMatchType;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

final class VoiceForwardHook {

    private static final String TAG = "WxHelperLite";
    private static final String ANCHOR_POPUP_SHOW = "is swiping, PASS tryShow";
    private static final String CLS_MM_POPUP_MENU = "com.tencent.mm.ui.widget.menu.MMPopupMenu";
    private static final String SELECT_CONVERSATION_UI = "com.tencent.mm.ui.transmit.SelectConversationUI";
    private static final String SNS_UI_PREFIX = "com.tencent.mm.plugin.sns.ui.";
    private static final int MENU_ID_FORWARD_VOICE = 0x574C16;
    static final String MENU_TITLE = "转发语音";
    private static final int REQ_CODE_FORWARD_VOICE = 0x574C;
    private static final int MSG_TYPE_VOICE = 34;
    private static final long PENDING_TTL_MS = 120_000L;
    private static final long MAX_VOICE_BYTES = 8L * 1024L * 1024L;
    private static final int SCAN_MAX_ENTRIES = 8000;
    private static final long SCAN_DEADLINE_MS = 2000L;

    private static final Pattern PATTERN_VOICE_LENGTH_XML =
            Pattern.compile("voicelength\\s*=\\s*\"(\\d+)\"");
    private static final Pattern PATTERN_COLON_STRIPPED =
            Pattern.compile("^(\\d+):[01](?::|$)");
    private static final Pattern PATTERN_COLON_WITH_TALKER =
            Pattern.compile("^[^:\\n]+:(\\d+):[01](?::|$)");

    private static final Set<String> CHAT_MENU_TITLES = new HashSet<>(Arrays.asList(
            "复制", "转发", "收藏", "删除", "多选", "引用", "提醒", "翻译",
            "听筒播放", "扬声器播放", "转为文字", "从头播放", "语音转文字", "转文字",
            "隐藏文字", "收起文字", "倍速播放", "设为浮窗", "暂停播放", "继续播放",
            "撤回", "编辑", "搜一搜", "从当前听", "存表情", "添加到表情", "保存到手机"
    ));

    private static final Set<String> EXCLUDED_MENU_TITLES = new HashSet<>(Arrays.asList(
            "动态长截图", "伪集赞", "伪评论",
            "标为已读", "标为未读", "置顶聊天", "取消置顶",
            "消息免打扰", "取消免打扰", "删除该聊天", "不显示该聊天"
    ));

    private static final class PendingVoiceForward {
        final File sourceFile;
        final boolean isTempFile;
        final int durationMs;
        final String sourceImgPath;
        final long createdAtMs;

        PendingVoiceForward(
                File sourceFile,
                boolean isTempFile,
                int durationMs,
                String sourceImgPath,
                long createdAtMs) {
            this.sourceFile = sourceFile;
            this.isTempFile = isTempFile;
            this.durationMs = durationMs;
            this.sourceImgPath = sourceImgPath;
            this.createdAtMs = createdAtMs;
        }
    }

    private static final class ResolvedTarget {
        final Object msgInfo;
        final View anchorView;

        ResolvedTarget(Object msgInfo, View anchorView) {
            this.msgInfo = msgInfo;
            this.anchorView = anchorView;
        }
    }

    private final AntiRevokeHook antiRevokeHook;
    private final List<XposedInterface.HookHandle> activeHandles = new ArrayList<>();
    private final AtomicReference<View> lastLongPressedView = new AtomicReference<>();
    private final AtomicReference<Activity> lastLongPressedActivity = new AtomicReference<>();
    private final WeakHashMap<Object, WeakReference<View>> popupAnchorViews = new WeakHashMap<>();
    private final AtomicReference<PendingVoiceForward> pendingForward = new AtomicReference<>();
    private final AtomicInteger forwardCount = new AtomicInteger(0);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile long lastLongPressTimeMs = 0L;
    private volatile Class<?> msgInfoClass;
    private volatile XposedModule hostModule;
    private volatile boolean enabled = true;
    private volatile boolean installed = false;
    private volatile int popupHookCount = 0;
    private volatile String hookStatus = "未初始化";
    private volatile String lastPopupDiag = "未触发";
    private volatile String lastAction = "暂无";

    // Resolved WeChat voice APIs
    private volatile Method voiceStartRecordMethod;
    private volatile Method voiceFinishRecordMethod;
    private volatile Method voiceFullPathMethod;
    private volatile Method voiceMessagePathMethod;
    private volatile Method serviceManagerGetServiceMethod;
    private volatile Method sceneVoiceRunMethod;
    private volatile Method sceneVoiceStartMethod;
    private volatile Method sceneVoiceGetterMethod;
    private volatile Class<?> sceneVoiceGetterOwnerClass;
    private volatile Class<?> sceneVoiceServiceClass;
    private volatile Method vfsOpenReadMethod;
    private volatile Method vfsOpenWriteMethod;

    VoiceForwardHook(AntiRevokeHook antiRevokeHook) {
        this.antiRevokeHook = antiRevokeHook;
    }

    synchronized boolean install(
            XposedModule module, ClassLoader classLoader, String apkPath, DexResolver sharedResolver) {
        uninstall();
        this.hostModule = module;
        if (module == null || classLoader == null) {
            hookStatus = "缺少参数";
            return false;
        }

        RecallTipWriter.Targets resolved = antiRevokeHook != null ? antiRevokeHook.getTargets() : null;
        if (resolved != null) {
            this.msgInfoClass = resolved.msgInfoClass;
        }

        Class<?> popupClass = null;
        Method anchorMethod = null;
        DexResolver localResolver = null;
        DexResolver resolver = sharedResolver;
        try {
            if (resolver == null && apkPath != null && !apkPath.isEmpty()) {
                localResolver = new DexResolver(module, classLoader, apkPath);
                resolver = localResolver;
            }
            if (resolver != null) {
                anchorMethod = resolver.findMethodByString(ANCHOR_POPUP_SHOW);
                if (anchorMethod == null) {
                    anchorMethod = resolver.findMethodByStringsAnd("MicroMsg.MMPopupMenu", ANCHOR_POPUP_SHOW);
                }
                if (anchorMethod != null) {
                    popupClass = anchorMethod.getDeclaringClass();
                }
                resolveVoiceSendApis(module, resolver);
            }
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "VoiceForwardHook DexResolver error", t);
        } finally {
            if (localResolver != null) {
                localResolver.close();
            }
        }

        if (popupClass == null) {
            try {
                popupClass = classLoader.loadClass(CLS_MM_POPUP_MENU);
            } catch (Throwable ignored) {
            }
        }
        if (popupClass == null) {
            hookStatus = "未定位 MMPopupMenu";
            return false;
        }

        hookLongPressAnchor(module);
        hookActivityResults(module, classLoader);

        Set<Method> targets = new HashSet<>();
        List<Method> viewAnchorMethods = new ArrayList<>();
        for (Method m : popupClass.getDeclaredMethods()) {
            if (m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if ("tryShow".equals(m.getName()) && m.getReturnType() == boolean.class) {
                targets.add(m);
            } else if (!Modifier.isStatic(m.getModifiers()) && hasViewParameter(m)) {
                viewAnchorMethods.add(m);
            }
        }
        if (anchorMethod != null) {
            targets.add(anchorMethod);
        }

        int hookedCount = 0;
        for (Method m : targets) {
            final int idx = hookedCount;
            try {
                XposedInterface.HookHandle h = module.hook(m)
                        .setId("wx-helper-lite.voice-forward.tryshow-" + idx)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                onBeforePopupShow(module, chain.getThisObject());
                            } catch (Throwable t) {
                                module.log(Log.WARN, TAG, "voice forward popup inject error", t);
                            }
                            return chain.proceed();
                        });
                activeHandles.add(h);
                hookedCount++;
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "hook voice popup failed: " + m, t);
            }
        }

        int hookedAnchorMethods = 0;
        for (Method m : viewAnchorMethods) {
            if (hookedAnchorMethods >= 8) {
                break;
            }
            if (targets.contains(m)) {
                continue;
            }
            final int idx = hookedAnchorMethods;
            try {
                XposedInterface.HookHandle h = module.hook(m)
                        .setId("wx-helper-lite.voice-forward.view-anchor-" + idx)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            recordPopupViewArgs(chain.getThisObject(), chain.getArgs());
                            return chain.proceed();
                        });
                activeHandles.add(h);
                hookedAnchorMethods++;
            } catch (Throwable ignored) {
            }
        }

        this.popupHookCount = hookedCount;
        boolean apiReady = isSendPipelineReady();
        this.installed = hookedCount > 0 && apiReady;
        if (hookedCount <= 0) {
            hookStatus = "弹窗Hook失败(API=" + (apiReady ? "完整" : "缺:" + buildApiMissingDesc()) + ")";
        } else if (!apiReady) {
            hookStatus = "语音发包API缺失(" + buildApiMissingDesc() + ")";
        } else {
            hookStatus = "已就绪";
        }
        module.log(Log.INFO, TAG, "VoiceForwardHook install status=" + hookStatus
                + ", popupHooks=" + hookedCount
                + ", startRecord=" + shortMethod(voiceStartRecordMethod)
                + ", finishRecord=" + shortMethod(voiceFinishRecordMethod)
                + ", fullPath=" + shortMethod(voiceFullPathMethod)
                + ", sceneRun=" + shortMethod(sceneVoiceRunMethod)
                + ", sceneStart=" + shortMethod(sceneVoiceStartMethod)
                + ", sceneGetter=" + shortMethod(sceneVoiceGetterMethod));
        return hookedCount > 0;
    }

    private void resolveVoiceSendApis(XposedModule module, DexResolver resolver) {
        // 1. VoiceLogic.startRecord(talker[, prefix]) -> String fileName
        voiceStartRecordMethod = resolver.findMethodByStringsAndShape(
                StringMatchType.Contains,
                true,
                String.class,
                new Class<?>[] { String.class, String.class },
                2,
                "startRecord insert voicestg success");
        if (voiceStartRecordMethod == null) {
            voiceStartRecordMethod = resolver.findMethodByStringsAndShape(
                    StringMatchType.Contains,
                    true,
                    String.class,
                    new Class<?>[] { String.class },
                    1,
                    "startRecord insert voicestg success");
        }
        if (voiceStartRecordMethod == null) {
            Method candidate = resolver.findMethodByStringContains("startRecord insert voicestg success");
            if (isValidVoiceStartRecordMethod(candidate)) {
                voiceStartRecordMethod = candidate;
            }
        }
        if (voiceStartRecordMethod == null) {
            Method candidate1 = resolver.findMethodByStringsAndShape(
                    StringMatchType.Contains,
                    true,
                    String.class,
                    new Class<?>[] { String.class },
                    1,
                    "MicroMsg.VoiceLogic",
                    "startRecord");
            if (isValidVoiceStartRecordMethod(candidate1)) {
                voiceStartRecordMethod = candidate1;
            }
        }
        if (voiceStartRecordMethod == null) {
            Method candidate2 = resolver.findMethodByStringsAndShape(
                    StringMatchType.Contains,
                    true,
                    String.class,
                    new Class<?>[] { String.class, String.class },
                    2,
                    "MicroMsg.VoiceLogic",
                    "startRecord");
            if (isValidVoiceStartRecordMethod(candidate2)) {
                voiceStartRecordMethod = candidate2;
            }
        }

        // 2. VoiceLogic.finishRecord(fileName, durationMs[, scene[, MsgInfo[, msgSource]]]) -> boolean
        if (voiceStartRecordMethod != null) {
            Class<?> voiceLogicClass = voiceStartRecordMethod.getDeclaringClass();
            Method byStopAnchor = resolver.findMethodInClassByStringContains(
                    voiceLogicClass,
                    true,
                    boolean.class,
                    new Class<?>[] { String.class, int.class },
                    "stopRecord");
            if (isValidVoiceFinishRecordMethod(byStopAnchor)) {
                voiceFinishRecordMethod = byStopAnchor;
            }
            if (voiceFinishRecordMethod == null) {
                voiceFinishRecordMethod = findVoiceFinishRecordMethod(voiceLogicClass);
            }
        }

        // 3. Voice full path resolver: getAmrFullPath(fileName, create) or (resKey, fileName, create)
        voiceFullPathMethod = resolver.findMethodByStringsAndShape(
                StringMatchType.Contains,
                false,
                String.class,
                null,
                3,
                "getAmrFullPath cost:");
        if (voiceFullPathMethod != null && !isValidVoiceFullPathMethod(voiceFullPathMethod)) {
            voiceFullPathMethod = null;
        }
        if (voiceFullPathMethod == null) {
            voiceFullPathMethod = resolver.findMethodByStringsAndShape(
                    StringMatchType.Contains,
                    true,
                    String.class,
                    new Class<?>[] { String.class, boolean.class },
                    2,
                    "getAmrFullPath cost:");
        }
        if (voiceFullPathMethod == null) {
            Method candidate = resolver.findMethodByStringContains("getAmrFullPath cost:");
            if (isValidVoiceFullPathMethod(candidate)) {
                voiceFullPathMethod = candidate;
            }
        }
        if (voiceFullPathMethod == null) {
            Method candidate = resolver.findMethodByStringContains("getAmrFullPath");
            if (isValidVoiceFullPathMethod(candidate)) {
                voiceFullPathMethod = candidate;
            }
        }
        if (voiceFullPathMethod == null && voiceStartRecordMethod != null) {
            Method candidate = resolver.findMethodInClassByStringContains(
                    voiceStartRecordMethod.getDeclaringClass(),
                    true,
                    String.class,
                    new Class<?>[] { String.class },
                    "getFullPath");
            if (isValidVoiceFullPathMethod(candidate)) {
                voiceFullPathMethod = candidate;
            }
        }

        // 4. Optional message-aware voice path resolver for modern WeChat
        Method msgPathCandidate = resolver.findMethodByStringContains("[f11]getVoiceFullPath, businessType: ");
        if (isValidVoiceMessagePathMethod(msgPathCandidate)) {
            voiceMessagePathMethod = msgPathCandidate;
        }

        // 5. ServiceManager.getService(Class)
        serviceManagerGetServiceMethod = resolver.findMethodByStringsAndShape(
                StringMatchType.Equals,
                true,
                null,
                new Class<?>[] { Class.class },
                1,
                "calling getService(...)");
        if (serviceManagerGetServiceMethod == null) {
            serviceManagerGetServiceMethod = resolver.findMethodByStringsAndShape(
                    StringMatchType.Contains,
                    true,
                    null,
                    new Class<?>[] { Class.class },
                    1,
                    "calling getService(");
        }

        // 6. SceneVoiceService run / startRecvAndSend / getter
        sceneVoiceRunMethod = resolver.findMethodByStringsAndShape(
                StringMatchType.Equals,
                false,
                null,
                new Class<?>[0],
                0,
                "MicroMsg.SceneVoiceService",
                "run() %s");
        if (sceneVoiceRunMethod == null) {
            sceneVoiceRunMethod = resolver.findMethodByStringsAndShape(
                    StringMatchType.Contains,
                    false,
                    void.class,
                    new Class<?>[0],
                    0,
                    "MicroMsg.SceneVoiceService",
                    "run(");
        }
        sceneVoiceStartMethod = resolver.findMethodByStringsAnd(
                "MicroMsg.SceneVoiceService",
                "Start Recv[%s] :%s",
                "Start Send :");
        if (sceneVoiceStartMethod == null) {
            sceneVoiceStartMethod = resolver.findMethodByStringsAndShape(
                    StringMatchType.Contains,
                    false,
                    null,
                    null,
                    -1,
                    "MicroMsg.SceneVoiceService",
                    "Start Send");
        }
        if (sceneVoiceRunMethod != null) {
            sceneVoiceServiceClass = sceneVoiceRunMethod.getDeclaringClass();
        } else if (sceneVoiceStartMethod != null && !Modifier.isStatic(sceneVoiceStartMethod.getModifiers())) {
            sceneVoiceServiceClass = sceneVoiceStartMethod.getDeclaringClass();
        } else if (sceneVoiceStartMethod != null
                && sceneVoiceStartMethod.getParameterTypes().length == 1
                && !sceneVoiceStartMethod.getParameterTypes()[0].isPrimitive()) {
            sceneVoiceServiceClass = sceneVoiceStartMethod.getParameterTypes()[0];
        }

        Method holderMethod = resolver.findMethodByStringsAnd(
                "MicroMsg.SceneVoiceService",
                "//voicetrymore",
                "getVoiceService %s");
        if (holderMethod != null) {
            resolveSceneVoiceGetterFromHolder(holderMethod);
        }
        if (sceneVoiceGetterMethod == null) {
            Method subCoreMethod = resolver.findMethodByStringContains("getVoiceService %s");
            if (subCoreMethod == null) {
                subCoreMethod = resolver.findMethodByStringContains("MicroMsg.SubCoreVoice");
            }
            if (subCoreMethod == null) {
                subCoreMethod = resolver.findMethodByStringContains("//voicetrymore");
            }
            if (subCoreMethod != null) {
                resolveSceneVoiceGetterFromHolder(subCoreMethod);
            }
        }
        if (sceneVoiceRunMethod == null && sceneVoiceServiceClass != null) {
            sceneVoiceRunMethod = findZeroArgRunMethod(sceneVoiceServiceClass);
        }

        // 7. VFSFileOp helpers (for wcf:// URIs if applicable)
        Method vfsAnchor = resolver.findMethodByStringsAndShape(
                StringMatchType.Contains,
                false,
                null,
                null,
                -1,
                "MicroMsg.VFSFileOp",
                "Cannot resolve path or URI");
        if (vfsAnchor != null) {
            resolveVfsMethods(vfsAnchor.getDeclaringClass());
        }
    }

    private void resolveSceneVoiceGetterFromHolder(Method holderMethod) {
        if (holderMethod == null) {
            return;
        }
        Class<?> holderCls = holderMethod.getDeclaringClass();
        if (sceneVoiceServiceClass != null) {
            sceneVoiceGetterMethod = findSceneVoiceGetter(holderCls, sceneVoiceServiceClass);
            if (sceneVoiceGetterMethod != null) {
                sceneVoiceGetterOwnerClass = null;
                return;
            }
        }
        if (Modifier.isStatic(holderMethod.getModifiers())
                && holderMethod.getParameterCount() == 0
                && holderMethod.getReturnType() != void.class
                && !holderMethod.getReturnType().isPrimitive()) {
            holderMethod.setAccessible(true);
            sceneVoiceGetterMethod = holderMethod;
            sceneVoiceGetterOwnerClass = null;
            if (sceneVoiceServiceClass == null) {
                sceneVoiceServiceClass = holderMethod.getReturnType();
            }
            return;
        }
        if (sceneVoiceServiceClass != null) {
            Method instGetter = findInstanceSceneVoiceGetter(holderCls, sceneVoiceServiceClass);
            if (instGetter != null) {
                sceneVoiceGetterMethod = instGetter;
                sceneVoiceGetterOwnerClass = holderCls;
            }
        }
    }

    private static boolean isValidVoiceStartRecordMethod(Method method) {
        if (method == null || !Modifier.isStatic(method.getModifiers()) || method.getReturnType() != String.class) {
            return false;
        }
        Class<?>[] params = method.getParameterTypes();
        if (params.length == 1) {
            return params[0] == String.class;
        }
        if (params.length == 2) {
            return params[0] == String.class
                    && (params[1] == String.class
                    || params[1] == int.class
                    || params[1] == Integer.class
                    || params[1] == boolean.class
                    || params[1] == Boolean.class);
        }
        return false;
    }

    private static boolean isValidVoiceFinishRecordMethod(Method method) {
        if (method == null || !Modifier.isStatic(method.getModifiers()) || method.getReturnType() != boolean.class) {
            return false;
        }
        Class<?>[] params = method.getParameterTypes();
        if (params.length < 2 || params.length > 5) {
            return false;
        }
        return params[0] == String.class
                && (params[1] == int.class || params[1] == Integer.class);
    }

    private Method findVoiceFinishRecordMethod(Class<?> voiceLogicClass) {
        if (voiceLogicClass == null) {
            return null;
        }
        Method best = null;
        int bestScore = -1;
        Method twoParamFallback = null;
        for (Method m : voiceLogicClass.getDeclaredMethods()) {
            if (m.isBridge() || m.isSynthetic() || !Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            if (m.getReturnType() != boolean.class) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length < 2 || params.length > 5) {
                continue;
            }
            if (params[0] != String.class) {
                continue;
            }
            if (params[1] != int.class && params[1] != Integer.class) {
                continue;
            }
            if (params.length == 2) {
                if (twoParamFallback == null) {
                    twoParamFallback = m;
                }
                continue;
            }
            if (params[2] != int.class && params[2] != Integer.class) {
                continue;
            }
            if (params.length >= 4) {
                Class<?> p3 = params[3];
                boolean allowedFourth = p3 == String.class
                        || p3 == boolean.class
                        || p3 == Boolean.class
                        || p3.getName().startsWith("com.tencent.mm.storage.")
                        || (msgInfoClass != null && p3.isAssignableFrom(msgInfoClass));
                if (!allowedFourth) {
                    continue;
                }
            }
            if (params.length == 5 && params[4] != String.class) {
                continue;
            }
            int score = params.length;
            if (score > bestScore) {
                best = m;
                bestScore = score;
            }
        }
        Method selected = best != null ? best : twoParamFallback;
        if (selected != null) {
            selected.setAccessible(true);
        }
        return selected;
    }

    private static boolean isValidVoiceFullPathMethod(Method method) {
        if (method == null || method.getReturnType() != String.class) {
            return false;
        }
        Class<?>[] params = method.getParameterTypes();
        if (params.length == 1) {
            return params[0] == String.class;
        }
        if (params.length == 2) {
            return params[0] == String.class
                    && (params[1] == boolean.class || params[1] == Boolean.class);
        }
        return params.length == 3
                && !params[0].isPrimitive()
                && params[1] == String.class
                && (params[2] == boolean.class || params[2] == Boolean.class);
    }

    private static boolean isValidVoiceMessagePathMethod(Method method) {
        if (method == null
                || Modifier.isStatic(method.getModifiers())
                || Modifier.isAbstract(method.getModifiers())
                || method.getReturnType() != String.class) {
            return false;
        }
        Class<?>[] params = method.getParameterTypes();
        return params.length == 3
                && !params[0].isPrimitive()
                && params[0].getName().startsWith("com.tencent.mm.storage.")
                && params[1] == String.class
                && (params[2] == boolean.class || params[2] == Boolean.class);
    }

    private static Method findSceneVoiceGetter(Class<?> holderCls, Class<?> serviceCls) {
        if (holderCls == null || serviceCls == null) {
            return null;
        }
        Method best = null;
        for (Method m : holderCls.getDeclaredMethods()) {
            if (m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if (!Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0) {
                continue;
            }
            Class<?> ret = m.getReturnType();
            if (ret == void.class || ret.isPrimitive()) {
                continue;
            }
            if (serviceCls.equals(ret)) {
                m.setAccessible(true);
                return m;
            }
            if (ret.isAssignableFrom(serviceCls) && best == null) {
                best = m;
            }
        }
        if (best != null) {
            best.setAccessible(true);
        }
        return best;
    }

    private static Method findInstanceSceneVoiceGetter(Class<?> holderCls, Class<?> serviceCls) {
        if (holderCls == null || serviceCls == null) {
            return null;
        }
        Method best = null;
        for (Method m : holderCls.getDeclaredMethods()) {
            if (m.isBridge() || m.isSynthetic()) {
                continue;
            }
            if (Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 0) {
                continue;
            }
            Class<?> ret = m.getReturnType();
            if (ret == void.class || ret.isPrimitive()) {
                continue;
            }
            if (serviceCls.equals(ret)) {
                m.setAccessible(true);
                return m;
            }
            if (ret.isAssignableFrom(serviceCls) && best == null) {
                best = m;
            }
        }
        if (best != null) {
            best.setAccessible(true);
        }
        return best;
    }

    private static Method findZeroArgRunMethod(Class<?> serviceCls) {
        for (Class<?> c = serviceCls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod("run");
                if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class) {
                    m.setAccessible(true);
                    return m;
                }
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private void resolveVfsMethods(Class<?> vfsCls) {
        if (vfsCls == null) {
            return;
        }
        for (Method m : vfsCls.getDeclaredMethods()) {
            if (m.isBridge() || m.isSynthetic() || !Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (vfsOpenReadMethod == null
                    && params.length == 1
                    && params[0] == String.class
                    && InputStream.class.isAssignableFrom(m.getReturnType())) {
                m.setAccessible(true);
                vfsOpenReadMethod = m;
            } else if (vfsOpenWriteMethod == null
                    && params.length == 2
                    && params[0] == String.class
                    && (params[1] == boolean.class || params[1] == Boolean.class)
                    && OutputStream.class.isAssignableFrom(m.getReturnType())) {
                m.setAccessible(true);
                vfsOpenWriteMethod = m;
            }
        }
    }

    private boolean hasSceneVoiceTrigger() {
        boolean hasStaticTrigger =
                (sceneVoiceRunMethod != null && Modifier.isStatic(sceneVoiceRunMethod.getModifiers()))
                        || (sceneVoiceStartMethod != null && Modifier.isStatic(sceneVoiceStartMethod.getModifiers()));
        if (hasStaticTrigger) {
            return true;
        }
        boolean hasMethod = sceneVoiceRunMethod != null || sceneVoiceStartMethod != null;
        boolean hasReceiverPath = sceneVoiceGetterMethod != null || serviceManagerGetServiceMethod != null;
        return hasMethod && hasReceiverPath;
    }

    private boolean isSendPipelineReady() {
        return voiceStartRecordMethod != null
                && voiceFinishRecordMethod != null
                && voiceFullPathMethod != null
                && hasSceneVoiceTrigger();
    }

    private String buildApiMissingDesc() {
        List<String> missing = new ArrayList<>();
        if (voiceStartRecordMethod == null) missing.add("startRecord");
        if (voiceFinishRecordMethod == null) missing.add("finishRecord");
        if (voiceFullPathMethod == null) missing.add("fullPath");
        if (sceneVoiceRunMethod == null && sceneVoiceStartMethod == null) {
            missing.add("sceneVoice");
        } else if (!hasSceneVoiceTrigger()) {
            missing.add("serviceMgr");
        }
        return TextUtils.join(",", missing);
    }

    private void hookLongPressAnchor(XposedModule module) {
        try {
            Method m2 = View.class.getDeclaredMethod("performLongClick", float.class, float.class);
            activeHandles.add(module.hook(m2)
                    .setId("wx-helper-lite.voice-forward.longclick-xy")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        recordLongPressedView(chain.getThisObject());
                        return chain.proceed();
                    }));
        } catch (Throwable ignored) {
        }
        try {
            Method m0 = View.class.getDeclaredMethod("performLongClick");
            activeHandles.add(module.hook(m0)
                    .setId("wx-helper-lite.voice-forward.longclick")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        recordLongPressedView(chain.getThisObject());
                        return chain.proceed();
                    }));
        } catch (Throwable ignored) {
        }
    }

    private void hookActivityResults(XposedModule module, ClassLoader classLoader) {
        try {
            Method actOnResult = Activity.class.getDeclaredMethod(
                    "onActivityResult", int.class, int.class, Intent.class);
            activeHandles.add(module.hook(actOnResult)
                    .setId("wx-helper-lite.voice-forward.activity-result")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (isOurVoiceForwardActivityResult(chain)) {
                            dispatchActivityResultHook(chain);
                            return null;
                        }
                        return chain.proceed();
                    }));
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "VoiceForwardHook failed to hook Activity.onActivityResult", t);
        }

        hookSubclassActivityResult(module, classLoader, "com.tencent.mm.ui.MMFragmentActivity",
                "wx-helper-lite.voice-forward.mmfragment-result");
        hookSubclassActivityResult(module, classLoader, "com.tencent.mm.ui.MMActivity",
                "wx-helper-lite.voice-forward.mmactivity-result");
        hookSubclassActivityResult(module, classLoader, "com.tencent.mm.ui.LauncherUI",
                "wx-helper-lite.voice-forward.launcher-result");
        hookSubclassActivityResult(module, classLoader, "com.tencent.mm.ui.chatting.ChattingUI",
                "wx-helper-lite.voice-forward.chatting-result");
    }

    private void hookSubclassActivityResult(
            XposedModule module, ClassLoader classLoader, String clsName, String hookId) {
        try {
            Class<?> cls = Class.forName(clsName, false, classLoader);
            Method m = cls.getDeclaredMethod("onActivityResult", int.class, int.class, Intent.class);
            activeHandles.add(module.hook(m)
                    .setId(hookId)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (isOurVoiceForwardActivityResult(chain)) {
                            dispatchActivityResultHook(chain);
                            return null;
                        }
                        return chain.proceed();
                    }));
        } catch (Throwable ignored) {
        }
    }

    private boolean isOurVoiceForwardActivityResult(XposedInterface.Chain chain) {
        List<Object> args = chain.getArgs();
        if (args == null || args.size() < 3) {
            return false;
        }
        return Integer.valueOf(REQ_CODE_FORWARD_VOICE).equals(args.get(0))
                && pendingForward.get() != null;
    }

    private void dispatchActivityResultHook(XposedInterface.Chain chain) {
        List<Object> args = chain.getArgs();
        if (args == null || args.size() < 3) {
            return;
        }
        Object reqObj = args.get(0);
        Object resObj = args.get(1);
        if (!(reqObj instanceof Integer) || !(resObj instanceof Integer)) {
            return;
        }
        int requestCode = (Integer) reqObj;
        int resultCode = (Integer) resObj;
        if (requestCode != REQ_CODE_FORWARD_VOICE) {
            return;
        }
        Intent data = args.get(2) instanceof Intent ? (Intent) args.get(2) : null;
        Activity act = chain.getThisObject() instanceof Activity ? (Activity) chain.getThisObject() : null;
        handleSelectResult(act, resultCode, data);
    }

    private static boolean hasViewParameter(Method method) {
        for (Class<?> pt : method.getParameterTypes()) {
            if (View.class.isAssignableFrom(pt)) {
                return true;
            }
        }
        return false;
    }

    private void recordPopupViewArgs(Object popupObj, List<Object> args) {
        if (popupObj == null || args == null) {
            return;
        }
        for (Object arg : args) {
            if (arg instanceof View) {
                View view = (View) arg;
                synchronized (popupAnchorViews) {
                    popupAnchorViews.put(popupObj, new WeakReference<>(view));
                }
                recordLongPressedView(view);
                break;
            }
        }
    }

    private void recordLongPressedView(Object thisObj) {
        if (!(thisObj instanceof View)) {
            return;
        }
        View view = (View) thisObj;
        Activity act = SnsLongScreenshotHook.unwrapActivity(view.getContext());
        if (act == null || act.getClass().getName().startsWith(SNS_UI_PREFIX)) {
            return;
        }
        lastLongPressedView.set(view);
        lastLongPressedActivity.set(act);
        lastLongPressTimeMs = System.currentTimeMillis();
    }

    private void onBeforePopupShow(XposedModule module, Object popupMenu) {
        if (!enabled || popupMenu == null) {
            return;
        }
        if (msgInfoClass == null && antiRevokeHook != null) {
            RecallTipWriter.Targets t = antiRevokeHook.getTargets();
            if (t != null) {
                msgInfoClass = t.msgInfoClass;
            }
        }

        Menu menu = SnsLongScreenshotHook.findMenuFieldValue(popupMenu);
        if (menu == null || !isChatMessageMenu(menu)) {
            return;
        }
        if (hasMenuId(menu, MENU_ID_FORWARD_VOICE) || hasMenuTitle(menu, MENU_TITLE)) {
            return;
        }

        Activity activity = SnsLongScreenshotHook.findActivityFromObject(popupMenu);
        if (activity == null) {
            activity = lastLongPressedActivity.get();
        }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (activity.getClass().getName().startsWith(SNS_UI_PREFIX)) {
            return;
        }

        List<View> candidates = resolveCandidateAnchorViews(activity, popupMenu);
        ResolvedTarget resolvedTarget = resolveMsgInfo(candidates, popupMenu);
        if (resolvedTarget == null || resolvedTarget.msgInfo == null) {
            lastPopupDiag = "未定位MsgInfo";
            return;
        }
        Object msgInfo = resolvedTarget.msgInfo;
        Integer typeObj = readIntField(msgInfo, "field_type");
        if (typeObj == null || typeObj != MSG_TYPE_VOICE) {
            lastPopupDiag = "非语音(type=" + typeObj + ")";
            return;
        }
        String imgPath = readStringField(msgInfo, "field_imgPath");
        if (TextUtils.isEmpty(imgPath)) {
            lastPopupDiag = "语音缺imgPath";
            return;
        }

        MenuItem addedItem = menu.add(0, MENU_ID_FORWARD_VOICE, 0, MENU_TITLE);
        if (addedItem == null) {
            lastPopupDiag = "菜单添加失败";
            return;
        }
        lastPopupDiag = "已注入";
        Drawable icon = createForwardDrawable(activity);
        if (icon != null) {
            addedItem.setIcon(icon);
        }

        final Activity targetActivity = activity;
        final Object targetMsgInfo = msgInfo;
        final String targetImgPath = imgPath.trim();
        final AtomicBoolean triggered = new AtomicBoolean(false);

        addedItem.setOnMenuItemClickListener(item -> {
            if (triggered.compareAndSet(false, true)) {
                SnsLongScreenshotHook.dismissPopupWindows(popupMenu);
                startVoiceForwardFlow(module, targetActivity, targetMsgInfo, targetImgPath);
            }
            return true;
        });

        wrapMenuItemSelectedListener(module, popupMenu, targetActivity, targetMsgInfo, targetImgPath, triggered);
    }

    private void wrapMenuItemSelectedListener(
            XposedModule module,
            Object popupMenu,
            Activity activity,
            Object msgInfo,
            String imgPath,
            AtomicBoolean triggered) {
        SnsLongScreenshotHook.FieldHolder holder = SnsLongScreenshotHook.findMenuListenerHolder(popupMenu);
        if (holder == null) {
            return;
        }
        try {
            holder.field.setAccessible(true);
            final Object existing = holder.field.get(holder.owner);
            Class<?> listenerInterface = findListenerInterface(holder.field.getType(), existing);
            if (listenerInterface == null || !listenerInterface.isInterface()) {
                return;
            }
            Object proxy = Proxy.newProxyInstance(
                    listenerInterface.getClassLoader(),
                    new Class<?>[] { listenerInterface },
                    new ForwardListenerInvocationHandler(
                            module, existing, popupMenu, activity, msgInfo, imgPath, triggered));
            holder.field.set(holder.owner, proxy);
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "VoiceForwardHook wrapMenuItemSelectedListener failed", t);
        }
    }

    private static Class<?> findListenerInterface(Class<?> declaredType, Object existing) {
        if (declaredType != null && declaredType.isInterface()) {
            return declaredType;
        }
        if (existing != null) {
            for (Class<?> iface : existing.getClass().getInterfaces()) {
                if (iface == MenuItem.OnMenuItemClickListener.class
                        || SnsLongScreenshotHook.isTwoArgMenuSelectInterface(iface)) {
                    return iface;
                }
            }
        }
        return null;
    }

    private final class ForwardListenerInvocationHandler implements InvocationHandler {
        private final XposedModule module;
        private final Object existing;
        private final Object popupMenu;
        private final Activity activity;
        private final Object msgInfo;
        private final String imgPath;
        private final AtomicBoolean triggered;

        ForwardListenerInvocationHandler(
                XposedModule module,
                Object existing,
                Object popupMenu,
                Activity activity,
                Object msgInfo,
                String imgPath,
                AtomicBoolean triggered) {
            this.module = module;
            this.existing = existing;
            this.popupMenu = popupMenu;
            this.activity = activity;
            this.msgInfo = msgInfo;
            this.imgPath = imgPath;
            this.triggered = triggered;
        }

        @Override
        public Object invoke(Object proxyObj, Method method, Object[] args) throws Throwable {
            if (method.getDeclaringClass() == Object.class) {
                return handleObjectMethod(proxyObj, method, args);
            }
            if (args != null && args.length >= 1 && args[0] instanceof MenuItem) {
                MenuItem item = (MenuItem) args[0];
                if (item.getItemId() == MENU_ID_FORWARD_VOICE
                        || (item.getTitle() != null && MENU_TITLE.equals(item.getTitle().toString().trim()))) {
                    if (triggered.compareAndSet(false, true)) {
                        SnsLongScreenshotHook.dismissPopupWindows(popupMenu);
                        startVoiceForwardFlow(module, activity, msgInfo, imgPath);
                    }
                    return method.getReturnType() == boolean.class ? Boolean.TRUE : null;
                }
            }
            if (existing != null) {
                try {
                    return method.invoke(existing, args);
                } catch (Throwable t) {
                    module.log(Log.WARN, TAG, "delegate voice forward menu listener error", t);
                }
            }
            return defaultReturnValue(method.getReturnType());
        }
    }

    private void startVoiceForwardFlow(
            XposedModule module, Activity activity, Object msgInfo, String imgPath) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (!isSendPipelineReady()) {
            showToast(activity, "语音发送引擎未就绪(" + buildApiMissingDesc() + ")，请在设置页重新检测 Hook");
            return;
        }

        Thread worker = new Thread(() -> {
            File localFile = null;
            boolean isTemp = false;
            try {
                File direct = resolveLocalVoiceFile(activity, msgInfo, imgPath);
                if (direct != null && direct.isFile() && direct.length() > 8L) {
                    localFile = direct;
                } else {
                    String resolvedPath = resolveVoicePathString(msgInfo, imgPath);
                    if (!TextUtils.isEmpty(resolvedPath) && vfsOpenReadMethod != null) {
                        File staged = copyVfsToTempFile(activity, resolvedPath);
                        if (staged != null && staged.isFile() && staged.length() > 8L) {
                            localFile = staged;
                            isTemp = true;
                        }
                    }
                }
            } catch (Throwable t) {
                module.log(Log.WARN, TAG, "VoiceForwardHook resolve source failed", t);
            }

            final File sourceFile = localFile;
            final boolean tempFlag = isTemp;
            if (sourceFile == null || !sourceFile.isFile() || sourceFile.length() < 8L) {
                runOnUiThread(activity, () ->
                        showToast(activity, "未找到本地语音文件，请先点击播放该语音后再转发"));
                return;
            }

            int durationMs = parseVoiceDurationMs(msgInfo, sourceFile);
            PendingVoiceForward next = new PendingVoiceForward(
                    sourceFile, tempFlag, durationMs, imgPath, SystemClock.elapsedRealtime());

            runOnUiThread(activity, () -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    cleanupTempFile(next);
                    return;
                }
                PendingVoiceForward old = pendingForward.getAndSet(next);
                cleanupTempFile(old);
                try {
                    Intent intent = new Intent();
                    intent.setClassName("com.tencent.mm", SELECT_CONVERSATION_UI);
                    intent.putExtra("select_is_ret", true);
                    intent.putExtra("mutil_select_is_ret", true);
                    intent.putExtra("Select_Conv_Type", 3);
                    intent.putExtra("Select_Conv_From", 0);
                    intent.putExtra("Select_Conv_User", "");
                    intent.putExtra("Select_Conv_Forward", false);
                    intent.putExtra("Select_Conv_ui_title", MENU_TITLE);
                    activity.startActivityForResult(intent, REQ_CODE_FORWARD_VOICE);
                } catch (Throwable t) {
                    pendingForward.compareAndSet(next, null);
                    cleanupTempFile(next);
                    module.log(Log.WARN, TAG, "VoiceForwardHook failed to start SelectConversationUI", t);
                    showToast(activity, "无法打开微信联系人选择页：" + t.getClass().getSimpleName());
                }
            });
        }, "wx-lite-voice-resolve");
        worker.setDaemon(true);
        worker.start();
    }

    private void handleSelectResult(Activity activity, int resultCode, Intent data) {
        PendingVoiceForward pending = pendingForward.getAndSet(null);
        if (pending == null) {
            return;
        }
        try {
            if (SystemClock.elapsedRealtime() - pending.createdAtMs > PENDING_TTL_MS) {
                if (activity != null) {
                    showToast(activity, "语音转发已超时，请重新长按转发");
                }
                return;
            }
            if (resultCode != Activity.RESULT_OK || data == null) {
                return;
            }
            List<String> targets = extractSelectedTalkers(data);
            if (targets.isEmpty()) {
                if (activity != null) {
                    showToast(activity, "未选择发送对象");
                }
                return;
            }
            Context toastCtx = activity != null ? activity : hostAppContext();
            dispatchForwardVoiceTargets(toastCtx, targets, pending);
        } finally {
            cleanupTempFile(pending);
        }
    }

    private Context hostAppContext() {
        Activity act = lastLongPressedActivity.get();
        return act != null ? act.getApplicationContext() : null;
    }

    private void dispatchForwardVoiceTargets(
            Context toastCtx, List<String> targets, PendingVoiceForward pending) {
        Runnable task = () -> {
            int ok = 0;
            String failStage = "";
            String prefix = (pending.sourceImgPath != null && pending.sourceImgPath.startsWith("silk_"))
                    ? "silk_"
                    : "amr_";
            for (String talker : targets) {
                String[] stageErr = new String[1];
                try {
                    if (sendSingleVoice(talker, prefix, pending.sourceFile, pending.durationMs, stageErr)) {
                        ok++;
                    } else if (failStage.isEmpty()) {
                        failStage = stageErr[0] != null ? stageErr[0] : "发送调用返回失败";
                    }
                } catch (Throwable t) {
                    if (failStage.isEmpty()) {
                        failStage = t.getClass().getSimpleName();
                    }
                    if (hostModule != null) {
                        hostModule.log(Log.WARN, TAG, "VoiceForward send failed to target", t);
                    }
                }
            }

            if (ok > 0) {
                forwardCount.addAndGet(ok);
                lastAction = "转发 " + ok + "/" + targets.size() + " 人 (" + (pending.durationMs / 1000) + "s)";
            } else {
                lastAction = "失败: " + failStage;
            }

            if (toastCtx != null) {
                if (ok == targets.size()) {
                    showToast(toastCtx, "已转发语音给 " + ok + " 个会话");
                } else if (ok > 0) {
                    showToast(toastCtx, "语音转发完成：" + ok + "/" + targets.size() + " 成功");
                } else {
                    showToast(toastCtx, "语音转发失败：" + (failStage.isEmpty() ? "未知错误" : failStage));
                }
            }
        };

        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            mainHandler.post(task);
        }
    }

    private boolean sendSingleVoice(
            String talker, String prefix, File sourceFile, int durationMs, String[] errOut)
            throws Exception {
        if (TextUtils.isEmpty(talker) || sourceFile == null || !sourceFile.isFile()) {
            if (errOut != null) errOut[0] = "无效会话或语音源文件";
            return false;
        }
        String newFileName = invokeStartRecord(talker, prefix);
        if (TextUtils.isEmpty(newFileName)) {
            if (errOut != null) errOut[0] = "startRecord返回空";
            return false;
        }
        String destPath = resolveFullPath(newFileName, true);
        if (TextUtils.isEmpty(destPath)) {
            if (errOut != null) errOut[0] = "目标语音路径为空";
            return false;
        }
        if (!copyFileToWeChatPath(sourceFile, destPath)) {
            if (errOut != null) errOut[0] = "写入语音文件失败";
            return false;
        }
        boolean finishOk = invokeFinishRecord(newFileName, durationMs);
        if (!finishOk && hostModule != null) {
            hostModule.log(Log.WARN, TAG, "finishRecord returned false, still waking SceneVoiceService");
        }
        boolean woken = triggerSceneVoiceService();
        if (!woken) {
            if (hostModule != null) {
                hostModule.log(Log.WARN, TAG, "triggerSceneVoiceService failed: no SceneVoiceService receiver");
            }
            if (errOut != null) errOut[0] = "未获取到SceneVoiceService实例";
            return false;
        }
        return true;
    }

    private String invokeStartRecord(String talker, String prefix) throws Exception {
        Method method = voiceStartRecordMethod;
        if (method == null) {
            return null;
        }
        Class<?>[] params = method.getParameterTypes();
        Object result;
        if (params.length == 1) {
            result = method.invoke(null, talker);
        } else if (params.length == 2) {
            if (params[1] == String.class) {
                result = method.invoke(null, talker, prefix);
            } else if (params[1] == int.class || params[1] == Integer.class) {
                result = method.invoke(null, talker, 0);
            } else if (params[1] == boolean.class || params[1] == Boolean.class) {
                result = method.invoke(null, talker, Boolean.FALSE);
            } else {
                throw new IllegalStateException("Unsupported startRecord p1: " + params[1].getName());
            }
        } else {
            throw new IllegalStateException("Unsupported startRecord params: " + params.length);
        }
        return result instanceof String ? (String) result : null;
    }

    private boolean invokeFinishRecord(String fileName, int durationMs) throws Exception {
        Method method = voiceFinishRecordMethod;
        Class<?>[] params = method.getParameterTypes();
        if (params.length < 2) {
            throw new IllegalStateException("Unsupported finishRecord params: " + params.length);
        }
        Object[] callArgs = new Object[params.length];
        callArgs[0] = fileName;
        callArgs[1] = durationMs;
        for (int i = 2; i < params.length; i++) {
            Class<?> pt = params[i];
            if (pt == int.class || pt == Integer.class) {
                callArgs[i] = 0;
            } else if (pt == long.class || pt == Long.class) {
                callArgs[i] = 0L;
            } else if (pt == boolean.class || pt == Boolean.class) {
                callArgs[i] = Boolean.FALSE;
            } else if (pt == String.class) {
                callArgs[i] = "";
            } else {
                callArgs[i] = null;
            }
        }
        Object result = method.invoke(null, callArgs);
        return result instanceof Boolean && (Boolean) result;
    }

    private boolean triggerSceneVoiceService() throws Exception {
        Object service = null;
        if (sceneVoiceGetterMethod != null) {
            Object getterTarget = Modifier.isStatic(sceneVoiceGetterMethod.getModifiers())
                    ? null
                    : getWeChatService(sceneVoiceGetterOwnerClass != null
                            ? sceneVoiceGetterOwnerClass
                            : sceneVoiceGetterMethod.getDeclaringClass());
            if (Modifier.isStatic(sceneVoiceGetterMethod.getModifiers()) || getterTarget != null) {
                service = sceneVoiceGetterMethod.invoke(getterTarget);
            }
        }
        if (service == null && sceneVoiceServiceClass != null) {
            service = getWeChatService(sceneVoiceServiceClass);
        }
        if (sceneVoiceRunMethod != null) {
            Object recv = Modifier.isStatic(sceneVoiceRunMethod.getModifiers())
                    ? null
                    : (service != null ? service : getWeChatService(sceneVoiceRunMethod.getDeclaringClass()));
            if (Modifier.isStatic(sceneVoiceRunMethod.getModifiers()) || recv != null) {
                sceneVoiceRunMethod.invoke(recv);
                return true;
            }
        }
        if (sceneVoiceStartMethod != null) {
            if (Modifier.isStatic(sceneVoiceStartMethod.getModifiers())) {
                if (sceneVoiceStartMethod.getParameterCount() == 0) {
                    sceneVoiceStartMethod.invoke(null);
                    return true;
                } else if (sceneVoiceStartMethod.getParameterCount() == 1) {
                    sceneVoiceStartMethod.invoke(null, service);
                    return true;
                }
            } else {
                Object recv = (service != null && sceneVoiceStartMethod.getDeclaringClass().isInstance(service))
                        ? service
                        : getWeChatService(sceneVoiceStartMethod.getDeclaringClass());
                if (recv != null) {
                    int pCount = sceneVoiceStartMethod.getParameterCount();
                    if (pCount == 0) {
                        sceneVoiceStartMethod.invoke(recv);
                        return true;
                    } else if (pCount == 1) {
                        sceneVoiceStartMethod.invoke(recv, service);
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean copyFileToWeChatPath(File source, String destPath) {
        if (destPath.startsWith("/")) {
            File target = new File(destPath);
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return false;
            }
            try (InputStream in = new FileInputStream(source);
                 OutputStream out = new FileOutputStream(target, false)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
                return target.isFile() && target.length() > 0L;
            } catch (Throwable ignored) {
            }
        }
        if (vfsOpenWriteMethod != null) {
            try (InputStream in = new FileInputStream(source);
                 OutputStream out = (OutputStream) vfsOpenWriteMethod.invoke(null, destPath, Boolean.FALSE)) {
                if (out == null) {
                    return false;
                }
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private File copyVfsToTempFile(Context context, String vfsPath) {
        if (context == null || TextUtils.isEmpty(vfsPath) || vfsOpenReadMethod == null) {
            return null;
        }
        try (InputStream in = (InputStream) vfsOpenReadMethod.invoke(null, vfsPath)) {
            if (in == null) {
                return null;
            }
            File temp = File.createTempFile("wxl_vf_", ".amr", context.getCacheDir());
            try (OutputStream out = new FileOutputStream(temp, false)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                out.flush();
            }
            if (temp.isFile() && temp.length() > 8L) {
                return temp;
            }
            if (!temp.delete()) {
                temp.deleteOnExit();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private File resolveLocalVoiceFile(Context context, Object msgInfo, String imgPath) {
        // 1. Modern msg-aware path resolver
        String msgPath = resolveVoiceMessagePath(msgInfo, imgPath);
        if (!TextUtils.isEmpty(msgPath) && msgPath.startsWith("/")) {
            File f = new File(msgPath);
            if (isValidVoiceFile(f)) {
                return f;
            }
        }

        // 2. Classic getAmrFullPath(imgPath, false)
        String fullPath = resolveFullPath(imgPath, false);
        if (!TextUtils.isEmpty(fullPath) && fullPath.startsWith("/")) {
            File f = new File(fullPath);
            if (isValidVoiceFile(f)) {
                return f;
            }
        }

        // 3. Direct MD5 voice2 path lookup + bounded scan
        if (context == null || TextUtils.isEmpty(imgPath)) {
            return null;
        }
        File dataDir = context.getFilesDir() != null ? context.getFilesDir().getParentFile() : null;
        if (dataDir == null) {
            return null;
        }
        String md5 = md5Hex(imgPath);
        String sub1 = (md5 != null && md5.length() >= 4) ? md5.substring(0, 2) : null;
        String sub2 = (md5 != null && md5.length() >= 4) ? md5.substring(2, 4) : null;

        File[] roots = new File[] {
                new File(dataDir, "MicroMsg"),
                new File(dataDir, "files/MicroMsg"),
                new File(dataDir, "cache/MicroMsg"),
                context.getExternalFilesDir(null)
        };

        if (sub1 != null && sub2 != null) {
            for (File root : roots) {
                File directHit = checkMd5VoiceRoot(root, imgPath, sub1, sub2);
                if (directHit != null) {
                    return directHit;
                }
            }
        }

        long deadline = SystemClock.elapsedRealtime() + SCAN_DEADLINE_MS;
        int[] budget = new int[] { SCAN_MAX_ENTRIES };
        Set<String> seen = new HashSet<>();
        for (File root : roots) {
            File scanned = scanVoiceDir(root, imgPath, 0, false, deadline, budget, seen);
            if (scanned != null) {
                return scanned;
            }
            if (budget[0] <= 0 || SystemClock.elapsedRealtime() >= deadline) {
                break;
            }
        }
        return null;
    }

    private String resolveVoicePathString(Object msgInfo, String imgPath) {
        String p = resolveVoiceMessagePath(msgInfo, imgPath);
        if (!TextUtils.isEmpty(p)) {
            return p;
        }
        return resolveFullPath(imgPath, false);
    }

    private String resolveVoiceMessagePath(Object msgInfo, String imgPath) {
        if (voiceMessagePathMethod == null || msgInfo == null || TextUtils.isEmpty(imgPath)) {
            return "";
        }
        try {
            if (!voiceMessagePathMethod.getParameterTypes()[0].isInstance(msgInfo)) {
                return "";
            }
            Object target = Modifier.isStatic(voiceMessagePathMethod.getModifiers())
                    ? null
                    : getWeChatService(voiceMessagePathMethod.getDeclaringClass());
            if (!Modifier.isStatic(voiceMessagePathMethod.getModifiers()) && target == null) {
                return "";
            }
            Object val = voiceMessagePathMethod.invoke(target, msgInfo, imgPath, Boolean.FALSE);
            return val instanceof String ? (String) val : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private String resolveFullPath(String fileName, boolean create) {
        if (voiceFullPathMethod == null || TextUtils.isEmpty(fileName)) {
            return "";
        }
        try {
            Object target = Modifier.isStatic(voiceFullPathMethod.getModifiers())
                    ? null
                    : getWeChatService(voiceFullPathMethod.getDeclaringClass());
            if (!Modifier.isStatic(voiceFullPathMethod.getModifiers()) && target == null) {
                return "";
            }
            Class<?>[] params = voiceFullPathMethod.getParameterTypes();
            if (params.length == 1) {
                Object val = voiceFullPathMethod.invoke(target, fileName);
                return val instanceof String ? (String) val : "";
            }
            if (params.length == 2) {
                Object val = voiceFullPathMethod.invoke(target, fileName, Boolean.valueOf(create));
                return val instanceof String ? (String) val : "";
            }
            Object resKey = defaultResourceKey(params[0]);
            if (resKey != null) {
                try {
                    Object val = voiceFullPathMethod.invoke(target, resKey, fileName, Boolean.valueOf(create));
                    if (val instanceof String && !TextUtils.isEmpty((String) val)) {
                        return (String) val;
                    }
                } catch (Throwable ignored) {
                }
            }
            Object fallbackVal = voiceFullPathMethod.invoke(target, null, fileName, Boolean.valueOf(create));
            return fallbackVal instanceof String ? (String) fallbackVal : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private Object getWeChatService(Class<?> serviceClass) {
        if (serviceClass == null || serviceManagerGetServiceMethod == null) {
            return null;
        }
        try {
            Object direct = serviceManagerGetServiceMethod.invoke(null, serviceClass);
            if (direct != null) {
                return direct;
            }
        } catch (Throwable ignored) {
        }
        for (Class<?> iface : serviceClass.getInterfaces()) {
            String name = iface.getName();
            if (name.startsWith("java.") || name.startsWith("android.") || name.startsWith("kotlin.")) {
                continue;
            }
            try {
                Object val = serviceManagerGetServiceMethod.invoke(null, iface);
                if (val != null) {
                    return val;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private static Object defaultResourceKey(Class<?> keyClass) {
        if (keyClass == null) {
            return null;
        }
        try {
            Field jField = keyClass.getDeclaredField("j");
            if (Modifier.isStatic(jField.getModifiers()) && keyClass.isAssignableFrom(jField.getType())) {
                jField.setAccessible(true);
                Object v = jField.get(null);
                if (v != null) {
                    return v;
                }
            }
        } catch (Throwable ignored) {
        }
        for (Field f : keyClass.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) && keyClass.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(null);
                    if (v != null) {
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static File checkMd5VoiceRoot(File root, String imgPath, String sub1, String sub2) {
        if (root == null || !root.isDirectory()) {
            return null;
        }
        File[] children = root.listFiles();
        if (children == null) {
            return null;
        }
        for (File child : children) {
            if (!child.isDirectory()) {
                continue;
            }
            String name = child.getName();
            if (name.length() != 32) {
                continue;
            }
            String[] folders = new String[] { "voice2", "voice" };
            for (String folder : folders) {
                File dir = new File(new File(new File(child, folder), sub1), sub2);
                if (!dir.isDirectory()) {
                    continue;
                }
                File f1 = new File(dir, "msg_" + imgPath + ".amr");
                if (isValidVoiceFile(f1)) {
                    return f1;
                }
                File f2 = new File(dir, imgPath + ".amr");
                if (isValidVoiceFile(f2)) {
                    return f2;
                }
                File f3 = new File(dir, imgPath);
                if (isValidVoiceFile(f3)) {
                    return f3;
                }
            }
        }
        return null;
    }

    private static File scanVoiceDir(
            File dir,
            String imgPath,
            int depth,
            boolean insideVoice,
            long deadline,
            int[] budget,
            Set<String> seen) {
        if (dir == null || !dir.isDirectory() || depth > 8 || budget[0] <= 0
                || SystemClock.elapsedRealtime() >= deadline) {
            return null;
        }
        String lowName = dir.getName().toLowerCase(Locale.ROOT);
        boolean inVoice = insideVoice || lowName.equals("voice") || lowName.equals("voice2") || lowName.equals("voice3");
        if (!inVoice && depth > 4) {
            return null;
        }
        if (!seen.add(dir.getAbsolutePath())) {
            return null;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return null;
        }
        for (File child : children) {
            if (--budget[0] <= 0 || SystemClock.elapsedRealtime() >= deadline) {
                return null;
            }
            if (child.isFile()) {
                if (inVoice && child.getName().contains(imgPath) && isValidVoiceFile(child)) {
                    return child;
                }
            } else if (child.isDirectory()) {
                if (!inVoice && depth <= 4) {
                    String n = child.getName();
                    String low = n.toLowerCase(Locale.ROOT);
                    if (!(low.startsWith("voice")
                            || low.equals("micromsg")
                            || low.equals("files")
                            || n.matches("[0-9a-fA-F]{32}"))) {
                        continue;
                    }
                }
                File found = scanVoiceDir(child, imgPath, depth + 1, inVoice, deadline, budget, seen);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static boolean isValidVoiceFile(File file) {
        return file != null && file.isFile() && file.canRead()
                && file.length() >= 16L && file.length() <= MAX_VOICE_BYTES;
    }

    private static int parseVoiceDurationMs(Object msgInfo, File sourceFile) {
        String rawContent = readStringField(msgInfo, "field_content");
        if (!TextUtils.isEmpty(rawContent)) {
            Matcher xmlMatcher = PATTERN_VOICE_LENGTH_XML.matcher(rawContent);
            if (xmlMatcher.find()) {
                int parsed = safeParseDuration(xmlMatcher.group(1));
                if (parsed > 0) {
                    return clampDurationMs(parsed);
                }
            }
            String body = rawContent;
            int nlSep = rawContent.indexOf(":\n");
            if (nlSep > 0 && nlSep < 64 && !rawContent.substring(0, nlSep).contains("<")) {
                body = rawContent.substring(nlSep + 2);
                Matcher strippedMatcher = PATTERN_COLON_STRIPPED.matcher(body.trim());
                if (strippedMatcher.find()) {
                    int parsed = safeParseDuration(strippedMatcher.group(1));
                    if (parsed > 0) {
                        return clampDurationMs(parsed);
                    }
                }
            }
            Matcher talkerMatcher = PATTERN_COLON_WITH_TALKER.matcher(body.trim());
            if (talkerMatcher.find()) {
                int parsed = safeParseDuration(talkerMatcher.group(1));
                if (parsed > 0) {
                    return clampDurationMs(parsed);
                }
            }
        }
        long bytes = sourceFile != null ? sourceFile.length() : 2000L;
        int estimated = (int) Math.max(1000L, (bytes * 1000L) / 2000L);
        return clampDurationMs(estimated);
    }

    private static int safeParseDuration(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static int clampDurationMs(int ms) {
        if (ms < 1000) {
            return 1000;
        }
        if (ms > 60_000) {
            return 60_000;
        }
        return ms;
    }

    private static List<String> extractSelectedTalkers(Intent data) {
        Set<String> result = new LinkedHashSet<>();
        String raw = data.getStringExtra("Select_Conv_User");
        if (!TextUtils.isEmpty(raw)) {
            for (String part : raw.split(",")) {
                if (part != null) {
                    String trimmed = part.trim();
                    if (!trimmed.isEmpty()) {
                        result.add(trimmed);
                    }
                }
            }
        }
        if (result.isEmpty()) {
            try {
                ArrayList<String> list = data.getStringArrayListExtra("Select_Conv_User");
                if (list != null) {
                    for (String item : list) {
                        if (item != null) {
                            String trimmed = item.trim();
                            if (!trimmed.isEmpty()) {
                                result.add(trimmed);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (result.isEmpty()) {
            String altRaw = data.getStringExtra("Select_Contact");
            if (!TextUtils.isEmpty(altRaw)) {
                for (String part : altRaw.split(",")) {
                    if (part != null) {
                        String trimmed = part.trim();
                        if (!trimmed.isEmpty()) {
                            result.add(trimmed);
                        }
                    }
                }
            }
        }
        return new ArrayList<>(result);
    }

    private static String md5Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                int v = b & 0xFF;
                if (v < 0x10) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void cleanupTempFile(PendingVoiceForward pending) {
        if (pending != null && pending.isTempFile && pending.sourceFile != null) {
            try {
                if (!pending.sourceFile.delete()) {
                    pending.sourceFile.deleteOnExit();
                }
            } catch (Throwable ignored) {
            }
        }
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

    private static boolean hasMenuId(Menu menu, int id) {
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (item != null && item.getItemId() == id) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasMenuTitle(Menu menu, String expected) {
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (item != null && item.getTitle() != null && expected.equals(item.getTitle().toString().trim())) {
                return true;
            }
        }
        return false;
    }

    private List<View> resolveCandidateAnchorViews(Activity activity, Object popupMenu) {
        List<View> candidates = new ArrayList<>();
        View decorRoot = activity != null && activity.getWindow() != null
                ? activity.getWindow().getDecorView().getRootView()
                : null;

        if (popupMenu != null) {
            View recordedAnchor = null;
            synchronized (popupAnchorViews) {
                WeakReference<View> ref = popupAnchorViews.get(popupMenu);
                if (ref != null) {
                    recordedAnchor = ref.get();
                }
            }
            if (recordedAnchor != null && SnsLongScreenshotHook.isViewInActivityWindow(activity, recordedAnchor)) {
                addCandidateView(candidates, recordedAnchor, decorRoot);
            }
        }

        View longPressed = lastLongPressedView.get();
        Activity longAct = lastLongPressedActivity.get();
        if (longPressed != null
                && longAct == activity
                && (System.currentTimeMillis() - lastLongPressTimeMs) < 3000L
                && SnsLongScreenshotHook.isViewInActivityWindow(activity, longPressed)) {
            addCandidateView(candidates, longPressed, decorRoot);
        }

        if (popupMenu != null) {
            List<View> popupViews = new ArrayList<>();
            Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            collectPopupViews(popupMenu, popupViews, 2, visited);

            for (View v : popupViews) {
                if (!(v instanceof AdapterView) && !isRecyclerView(v)) {
                    addCandidateView(candidates, v, decorRoot);
                }
            }
            for (View v : popupViews) {
                if (v instanceof AdapterView || isRecyclerView(v)) {
                    addCandidateView(candidates, v, decorRoot);
                }
            }
        }
        return candidates;
    }

    private static void addCandidateView(List<View> out, View v, View decorRoot) {
        if (v == null || out.contains(v)) {
            return;
        }
        if (decorRoot != null) {
            if (v == decorRoot) {
                return;
            }
            boolean sameRoot = v.getRootView() == decorRoot;
            boolean sameToken = v.getWindowToken() != null && v.getWindowToken() == decorRoot.getWindowToken();
            if (!sameRoot && !sameToken) {
                return;
            }
        }
        out.add(v);
    }

    private static void collectPopupViews(Object obj, List<View> out, int depth, Set<Object> visited) {
        if (obj == null || !visited.add(obj)) {
            return;
        }
        for (Class<?> cls = obj.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null) {
                        continue;
                    }
                    if (val instanceof View) {
                        View v = (View) val;
                        if (!out.contains(v)) {
                            out.add(v);
                        }
                    } else if (depth > 0 && !SnsLongScreenshotHook.isFrameworkClass(val.getClass().getName())) {
                        collectPopupViews(val, out, depth - 1, visited);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private ResolvedTarget resolveMsgInfo(List<View> candidateViews, Object popupMenu) {
        View primaryAnchor = candidateViews.isEmpty() ? null : candidateViews.get(0);
        for (View candidate : candidateViews) {
            Object fromTree = findMsgInfoFromViewTree(candidate);
            if (fromTree != null) {
                return new ResolvedTarget(fromTree, candidate);
            }
        }
        if (popupMenu != null) {
            Object fromPopup = findMsgInfoInObject(
                    popupMenu, 2, Collections.newSetFromMap(new IdentityHashMap<>()));
            if (fromPopup != null) {
                return new ResolvedTarget(fromPopup, primaryAnchor);
            }
            SnsLongScreenshotHook.FieldHolder holder = SnsLongScreenshotHook.findMenuListenerHolder(popupMenu);
            if (holder != null) {
                try {
                    holder.field.setAccessible(true);
                    Object listener = holder.field.get(holder.owner);
                    if (listener != null) {
                        Object fromListener = findMsgInfoInObject(
                                listener, 2, Collections.newSetFromMap(new IdentityHashMap<>()));
                        if (fromListener != null) {
                            return new ResolvedTarget(fromListener, primaryAnchor);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private Object findMsgInfoFromViewTree(View anchorView) {
        View cur = anchorView;
        View previousChild = null;
        int depth = 0;
        while (cur != null && depth < 10) {
            Object direct = inspectViewForMsgInfo(cur);
            if (direct != null) {
                return direct;
            }
            if (cur instanceof AdapterView && previousChild != null) {
                Object fromAdapter = findMsgInfoInAdapterView((AdapterView<?>) cur, previousChild);
                if (fromAdapter != null) {
                    return fromAdapter;
                }
            } else if (previousChild != null && isRecyclerView(cur)) {
                Object fromRv = findMsgInfoInRecyclerView(cur, previousChild);
                if (fromRv != null) {
                    return fromRv;
                }
            }
            ViewParent parent = cur.getParent();
            if (!(parent instanceof View)) {
                break;
            }
            previousChild = cur;
            cur = (View) parent;
            depth++;
        }

        View rowCandidate = anchorView;
        for (int i = 0; i < 7 && rowCandidate != null; i++) {
            ViewParent p = rowCandidate.getParent();
            if (!(p instanceof View)) {
                break;
            }
            View pv = (View) p;
            if (pv instanceof AdapterView || isRecyclerView(pv)) {
                break;
            }
            rowCandidate = pv;
        }
        return searchDescendantsForMsgInfo(rowCandidate);
    }

    private Object inspectViewForMsgInfo(View view) {
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Object tag = view.getTag();
        if (tag != null) {
            Object found = findMsgInfoInObject(tag, 3, visited);
            if (found != null) {
                return found;
            }
        }
        if (SnsLongScreenshotHook.VIEW_KEYED_TAGS_FIELD != null) {
            try {
                Object raw = SnsLongScreenshotHook.VIEW_KEYED_TAGS_FIELD.get(view);
                if (raw instanceof SparseArray) {
                    SparseArray<?> arr = (SparseArray<?>) raw;
                    for (int i = 0; i < arr.size(); i++) {
                        Object found = findMsgInfoInObject(arr.valueAt(i), 3, visited);
                        if (found != null) {
                            return found;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private Object searchDescendantsForMsgInfo(View root) {
        if (root == null) {
            return null;
        }
        ArrayDeque<View> queue = new ArrayDeque<>();
        queue.add(root);
        int count = 0;
        while (!queue.isEmpty() && count < 80) {
            View v = queue.poll();
            count++;
            Object found = inspectViewForMsgInfo(v);
            if (found != null) {
                return found;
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

    private Object findMsgInfoInAdapterView(AdapterView<?> adapterView, View child) {
        try {
            int pos = adapterView.getPositionForView(child);
            if (pos >= 0) {
                Object item = adapterView.getItemAtPosition(pos);
                if (item != null) {
                    return findMsgInfoInObject(item, 2, Collections.newSetFromMap(new IdentityHashMap<>()));
                }
            }
        } catch (Throwable ignored) {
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

    private Object findMsgInfoInRecyclerView(View rv, View child) {
        try {
            Method getChildViewHolder = rv.getClass().getMethod("getChildViewHolder", View.class);
            Object vh = getChildViewHolder.invoke(rv, child);
            if (vh != null) {
                return findMsgInfoInObject(vh, 3, Collections.newSetFromMap(new IdentityHashMap<>()));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private Object findMsgInfoInObject(Object obj, int maxDepth, Set<Object> visited) {
        if (obj == null || !visited.add(obj) || SnsLongScreenshotHook.isUiOrSystemObject(obj)) {
            return null;
        }
        if (isMsgInfoInstance(obj)) {
            return obj;
        }
        if (maxDepth <= 0) {
            return null;
        }
        for (Class<?> cls = obj.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null) {
                        continue;
                    }
                    Object found = findMsgInfoInObject(val, maxDepth - 1, visited);
                    if (found != null) {
                        return found;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private boolean isMsgInfoInstance(Object obj) {
        if (msgInfoClass != null) {
            return msgInfoClass.isInstance(obj);
        }
        return readLongField(obj, "field_msgId") != null
                && readStringField(obj, "field_talker") != null
                && readIntField(obj, "field_type") != null
                && hasField(obj.getClass(), "field_content");
    }

    private static Long readLongField(Object obj, String fieldName) {
        if (obj == null) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object v = f.get(obj);
                if (v instanceof Number) {
                    return ((Number) v).longValue();
                }
                return null;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static Integer readIntField(Object obj, String fieldName) {
        if (obj == null) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object v = f.get(obj);
                if (v instanceof Number) {
                    return ((Number) v).intValue();
                }
                return null;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static String readStringField(Object obj, String fieldName) {
        if (obj == null) {
            return null;
        }
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object v = f.get(obj);
                return v instanceof String ? (String) v : null;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean hasField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                c.getDeclaredField(name);
                return true;
            } catch (NoSuchFieldException ignored) {
            }
        }
        return false;
    }

    private static Drawable createForwardDrawable(Context context) {
        try {
            float density = context.getResources().getDisplayMetrics().density;
            int sizePx = Math.max(24, Math.round(24f * density));
            Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            float scale = sizePx / 24f;
            canvas.scale(scale, scale);

            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(0xFFFFFFFF);
            paint.setStyle(Paint.Style.FILL);

            Path arrow = new Path();
            arrow.moveTo(14f, 4.5f);
            arrow.lineTo(20.5f, 10.5f);
            arrow.lineTo(14f, 16.5f);
            arrow.lineTo(14f, 12.7f);
            arrow.quadTo(7.5f, 12.7f, 4.2f, 18.5f);
            arrow.quadTo(5.0f, 9.2f, 14f, 8.3f);
            arrow.close();
            canvas.drawPath(arrow, paint);

            BitmapDrawable drawable = new BitmapDrawable(context.getResources(), bmp);
            drawable.setBounds(0, 0, sizePx, sizePx);
            return drawable;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object handleObjectMethod(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        if ("toString".equals(name)) {
            return "VoiceForwardProxy@" + Integer.toHexString(System.identityHashCode(proxy));
        }
        if ("hashCode".equals(name)) {
            return System.identityHashCode(proxy);
        }
        if ("equals".equals(name)) {
            return proxy == (args != null && args.length > 0 ? args[0] : null);
        }
        return null;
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

    private void runOnUiThread(Activity activity, Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else if (activity != null) {
            activity.runOnUiThread(action);
        } else {
            mainHandler.post(action);
        }
    }

    private void showToast(Context ctx, String text) {
        if (ctx == null || TextUtils.isEmpty(text)) {
            return;
        }
        Runnable r = () -> {
            try {
                Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show();
            } catch (Throwable ignored) {
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private static String shortMethod(Method m) {
        return m != null ? m.getDeclaringClass().getSimpleName() + "." + m.getName() : "null";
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

    private String buildApiShapeSummary() {
        return "弹窗=" + popupHookCount
                + " | start=" + paramTag(voiceStartRecordMethod)
                + ",finish=" + paramTag(voiceFinishRecordMethod)
                + ",path=" + paramTag(voiceFullPathMethod)
                + ",svc=" + sceneSvcTag()
                + ",vfs=" + ((vfsOpenReadMethod != null && vfsOpenWriteMethod != null) ? "开" : "关");
    }

    private static String paramTag(Method m) {
        return m != null ? m.getParameterCount() + "参" : "无";
    }

    private String sceneSvcTag() {
        StringBuilder sb = new StringBuilder();
        sb.append(sceneVoiceRunMethod != null ? "run" : (sceneVoiceStartMethod != null ? "start" : "无"));
        sb.append('/');
        if (sceneVoiceGetterMethod != null) {
            sb.append(sceneVoiceGetterOwnerClass != null ? "inst" : "static");
        } else if (serviceManagerGetServiceMethod != null) {
            sb.append("srvMgr");
        } else {
            sb.append("无");
        }
        return sb.toString();
    }

    String getStatusSummary() {
        return "语音转发：" + hookStatus
                + "（" + buildApiShapeSummary()
                + " | 开关：" + (enabled ? "开启" : "关闭")
                + " / 已转发 " + forwardCount.get() + " 条"
                + " / 最近弹窗：" + lastPopupDiag
                + " / 最近：" + lastAction + "）";
    }

    String getSanitizedStatusSummary() {
        return "语音转发：" + hookStatus
                + "（" + buildApiShapeSummary()
                + " | 开关：" + (enabled ? "开启" : "关闭")
                + " / 已转发 " + forwardCount.get() + " 条"
                + " / 最近弹窗：" + lastPopupDiag + "）";
    }

    synchronized void uninstall() {
        installed = false;
        popupHookCount = 0;
        for (XposedInterface.HookHandle handle : activeHandles) {
            try {
                handle.unhook();
            } catch (Throwable ignored) {
            }
        }
        activeHandles.clear();
        synchronized (popupAnchorViews) {
            popupAnchorViews.clear();
        }
        cleanupTempFile(pendingForward.getAndSet(null));
        voiceStartRecordMethod = null;
        voiceFinishRecordMethod = null;
        voiceFullPathMethod = null;
        voiceMessagePathMethod = null;
        serviceManagerGetServiceMethod = null;
        sceneVoiceRunMethod = null;
        sceneVoiceStartMethod = null;
        sceneVoiceGetterMethod = null;
        sceneVoiceGetterOwnerClass = null;
        sceneVoiceServiceClass = null;
        vfsOpenReadMethod = null;
        vfsOpenWriteMethod = null;
        hookStatus = "未初始化";
        lastPopupDiag = "未触发";
    }
}
