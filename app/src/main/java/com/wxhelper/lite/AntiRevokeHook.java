package com.wxhelper.lite;

import android.database.Cursor;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

final class AntiRevokeHook {

    private static final String TAG = "WxHelperLite";
    private static final String ANCHOR_REVOKE = "doRevokeMsg xmlSrvMsgId=%d talker=%s isGet=%s";
    static final String DEFAULT_TIP_TEMPLATE = "对方尝试撤回了一条{type}消息（已防撤回）";

    private final List<XposedInterface.HookHandle> activeHandles = new ArrayList<>();
    private final List<XposedInterface.HookHandle> captureHandles = new ArrayList<>();
    private final AtomicBoolean storageCaptured = new AtomicBoolean(false);
    private final AtomicInteger interceptedCount = new AtomicInteger(0);
    private final AtomicInteger tipSuccessCount = new AtomicInteger(0);
    private final AtomicInteger tipFailCount = new AtomicInteger(0);

    private volatile RecallTipWriter.Targets targets;
    private volatile Object storage;
    private volatile boolean installed;
    private volatile boolean enabled = true;
    private volatile String tipTemplate = DEFAULT_TIP_TEMPLATE;

    private volatile String bridgeStatus = "未初始化";
    private volatile String revokeMethodDesc = "未定位";
    private volatile String insertSigDesc = "未知";
    private volatile String tipStatus = "未初始化";
    private volatile String lastTipDiag = "暂无";
    private volatile String lastError = "";
    private volatile String lastIntercepted = "暂无";

    synchronized boolean install(XposedModule module, ClassLoader classLoader, String apkPath) {
        return install(module, classLoader, apkPath, null);
    }

    synchronized boolean install(
            XposedModule module, ClassLoader classLoader, String apkPath, DexResolver sharedResolver) {
        uninstall();

        Method revokeMethod;
        RecallTipWriter.Targets resolvedTargets;
        DexResolver ownedResolver = null;
        try {
            DexResolver resolver = sharedResolver != null
                    ? sharedResolver
                    : (ownedResolver = new DexResolver(module, classLoader, apkPath));
            revokeMethod = resolver.findMethodByString(ANCHOR_REVOKE);
            resolvedTargets = RecallTipWriter.resolve(resolver);
            this.bridgeStatus = resolver.getBridgeMode();
            String resolverErr = resolver.getLastError();
            if (resolverErr != null && !resolverErr.isEmpty()) {
                this.lastError = resolverErr;
            }
        } finally {
            if (ownedResolver != null) {
                ownedResolver.close();
            }
        }

        if (revokeMethod == null) {
            this.revokeMethodDesc = "未找到(doRevokeMsg锚点未命中)";
            if (this.lastError.isEmpty()) {
                this.lastError = "未找到撤回入口方法";
            }
            this.tipStatus = resolvedTargets == null ? "未就绪" : "已解析(等待撤回入口)";
            module.log(Log.WARN, TAG, "Revoke entry method not found");
            return false;
        }

        Class<?>[] paramTypes = revokeMethod.getParameterTypes();
        this.revokeMethodDesc = revokeMethod.getDeclaringClass().getName()
                + "." + revokeMethod.getName() + "(" + paramTypes.length + "参: "
                + summarizeParamTypes(paramTypes) + ")";
        module.log(Log.INFO, TAG, "Resolved revokeMethod=" + revokeMethod
                + ", paramTypes=" + Arrays.toString(paramTypes));

        final int talkerIndex;
        final int svrIdIndex;
        if (paramTypes.length >= 2 && paramTypes[0] == String.class && isLongType(paramTypes[1])) {
            talkerIndex = 0;
            svrIdIndex = 1;
        } else {
            int foundTalker = -1;
            int foundSvrId = -1;
            for (int i = 0; i < paramTypes.length; i++) {
                if (foundTalker < 0 && paramTypes[i] == String.class) {
                    foundTalker = i;
                } else if (foundSvrId < 0 && isLongType(paramTypes[i])) {
                    foundSvrId = i;
                }
            }
            talkerIndex = foundTalker;
            svrIdIndex = foundSvrId;
            module.log(Log.WARN, TAG, "Non-standard revoke signature, using talkerIndex="
                    + talkerIndex + ", svrIdIndex=" + svrIdIndex);
        }

        final Class<?> returnType = revokeMethod.getReturnType();
        this.targets = resolvedTargets;
        if (resolvedTargets == null) {
            this.insertSigDesc = "未解析";
            this.tipStatus = "灰字提示不可用(仅保留原消息)";
            module.log(Log.WARN, TAG, "RecallTipWriter targets not resolved; will block revoke without grey tip");
        } else {
            this.insertSigDesc = resolvedTargets.insertMethod.getParameterCount() + "参";
            this.tipStatus = "已解析(insert=" + insertSigDesc + ")，等待捕获 Storage";
            Set<Method> hooked = new HashSet<>();
            hookStorageCaptureOnce(module, hooked, resolvedTargets.insertMethod, "wx-helper-lite.storage-insert");
            hookStorageCaptureOnce(module, hooked, resolvedTargets.lookupMethod, "wx-helper-lite.storage-lookup");
            hookStorageCaptureOnce(module, hooked, resolvedTargets.getByIdMethod, "wx-helper-lite.storage-getid");
            hookStorageCaptureOnce(module, hooked, resolvedTargets.updateMethod, "wx-helper-lite.storage-update");
            hookHighFreqStorageCaptures(module, hooked, resolvedTargets.storageClass, resolvedTargets.msgInfoClass);
        }

        try {
            XposedInterface.HookHandle revokeHandle = module.hook(revokeMethod)
                    .setId("wx-helper-lite.revoke")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        if (!enabled) {
                            return chain.proceed();
                        }

                        List<Object> args = chain.getArgs();
                        RecallTipWriter.Targets currentTargets = this.targets;
                        Object currentStorage = this.storage;
                        if (currentStorage == null && currentTargets != null) {
                            currentStorage = scanForStorage(
                                    chain.getThisObject(), args, currentTargets.storageClass);
                            if (currentStorage != null) {
                                onStorageCaptured(module, currentStorage, "revoke-scan");
                            }
                        }

                        String talker = null;
                        long msgSvrId = 0L;
                        Object argMsgInfo = null;
                        if (currentTargets != null && args != null) {
                            for (Object arg : args) {
                                if (arg != null && currentTargets.msgInfoClass.isInstance(arg)) {
                                    argMsgInfo = arg;
                                    break;
                                }
                            }
                        }
                        if (argMsgInfo != null) {
                            String mt = RecallTipWriter.readStringField(argMsgInfo, "field_talker");
                            if (isLikelyTalker(mt)) {
                                talker = mt;
                            }
                            Long ms = RecallTipWriter.readLongField(argMsgInfo, "field_msgSvrId");
                            if (ms != null && ms > 0L) {
                                msgSvrId = ms;
                            }
                        }
                        if (talker == null && talkerIndex >= 0 && talkerIndex < args.size()
                                && args.get(talkerIndex) instanceof String) {
                            String candidate = (String) args.get(talkerIndex);
                            if (isLikelyTalker(candidate)) {
                                talker = candidate;
                            }
                        }
                        if (talker == null && args != null) {
                            talker = findBestTalkerArg(args);
                        }
                        if (msgSvrId <= 0L && svrIdIndex >= 0 && svrIdIndex < args.size()
                                && args.get(svrIdIndex) instanceof Number) {
                            long val = ((Number) args.get(svrIdIndex)).longValue();
                            if (val > 0L) {
                                msgSvrId = val;
                            }
                        }
                        if (msgSvrId <= 0L && args != null) {
                            for (Object arg : args) {
                                if (arg instanceof Long) {
                                    long val = (Long) arg;
                                    if (val > 0L) {
                                        msgSvrId = val;
                                        break;
                                    }
                                }
                            }
                        }

                        Object origMsg = argMsgInfo != null
                                ? argMsgInfo
                                : RecallTipWriter.lookupMsgInfo(currentTargets, currentStorage, talker, msgSvrId);
                        if (origMsg != null && (talker == null || talker.isEmpty())) {
                            String mt = RecallTipWriter.readStringField(origMsg, "field_talker");
                            if (isLikelyTalker(mt)) {
                                talker = mt;
                            }
                        }
                        if (isSelfRevoke(args, origMsg)) {
                            module.log(Log.INFO, TAG, "Skipping self-revoke");
                            return chain.proceed();
                        }

                        interceptedCount.incrementAndGet();
                        lastIntercepted = "talker=" + talker + ", svrId=" + msgSvrId;
                        module.log(Log.INFO, TAG, "Intercepted revoke (" + interceptedCount.get() + ")");

                        try {
                            if (currentTargets == null) {
                                tipFailCount.incrementAndGet();
                                lastTipDiag = "noTargets";
                            } else if (currentStorage == null) {
                                tipFailCount.incrementAndGet();
                                lastTipDiag = "noStorage";
                            } else if (talker == null || talker.isEmpty()) {
                                tipFailCount.incrementAndGet();
                                lastTipDiag = "noTalker";
                            } else {
                                String[] diagOut = new String[1];
                                boolean inserted = RecallTipWriter.insertTip(
                                        currentTargets,
                                        currentStorage,
                                        talker,
                                        msgSvrId,
                                        this.tipTemplate,
                                        origMsg,
                                        diagOut);
                                if (inserted) {
                                    tipSuccessCount.incrementAndGet();
                                } else {
                                    tipFailCount.incrementAndGet();
                                }
                                lastTipDiag = diagOut[0] != null ? diagOut[0] : (inserted ? "ok" : "fail");
                                module.log(Log.INFO, TAG, "Inserted anti-revoke tip=" + inserted + " (" + lastTipDiag + ")");
                            }
                        } catch (Throwable t) {
                            tipFailCount.incrementAndGet();
                            lastTipDiag = "err(" + t.getClass().getSimpleName() + ")";
                            this.lastError = "写灰字异常: " + t.getClass().getSimpleName();
                            module.log(Log.WARN, TAG, "Failed to insert anti-revoke tip (message still kept)", t);
                        }

                        if (returnType == boolean.class) {
                            return Boolean.FALSE;
                        }
                        return null;
                    });

            activeHandles.add(revokeHandle);
            this.installed = true;
            this.lastError = "";
            module.log(Log.INFO, TAG, "Anti-revoke hook installed on " + revokeMethod);
            return true;
        } catch (Throwable t) {
            this.installed = false;
            this.lastError = "Hook失败: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            module.log(Log.ERROR, TAG, "Failed to hook revokeMethod", t);
            return false;
        }
    }

    private void onStorageCaptured(XposedModule module, Object instance, String sourceTag) {
        if (instance != null && storageCaptured.compareAndSet(false, true)) {
            this.storage = instance;
            this.tipStatus = "已就绪(Storage已捕获/" + sourceTag + ")";
            module.log(Log.INFO, TAG, "Captured MsgInfoStorage via " + sourceTag + ": " + instance.getClass().getName());
            releaseCaptureHooks();
        }
    }

    private void hookHighFreqStorageCaptures(
            XposedModule module, Set<Method> alreadyHooked, Class<?> storageClass, Class<?> msgInfoClass) {
        if (module == null || storageClass == null) {
            return;
        }
        List<Method> tier1 = new ArrayList<>();
        List<Method> tier2 = new ArrayList<>();
        List<Method> tier3 = new ArrayList<>();
        for (Method m : storageClass.getDeclaredMethods()) {
            if (alreadyHooked.contains(m) || m.isBridge() || m.isSynthetic()
                    || Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?> ret = m.getReturnType();
            Class<?>[] params = m.getParameterTypes();
            if (params.length >= 1 && params[0] == String.class
                    && (ret == msgInfoClass || Cursor.class.isAssignableFrom(ret))) {
                tier1.add(m);
            } else if (ret == msgInfoClass
                    && ((params.length == 1 && isLongType(params[0]))
                    || (params.length == 2 && params[0] == String.class && isLongType(params[1])))) {
                tier2.add(m);
            } else if (Cursor.class.isAssignableFrom(ret)) {
                tier3.add(m);
            }
        }
        int hooked = 0;
        for (List<Method> tier : Arrays.asList(tier1, tier2, tier3)) {
            for (Method m : tier) {
                if (hooked >= 12) {
                    return;
                }
                if (hookStorageCaptureOnce(module, alreadyHooked, m, "wx-helper-lite.storage-hf-" + (++hooked))) {
                    // hooked counter already incremented
                }
            }
        }
    }

    private Object scanForStorage(Object self, List<Object> args, Class<?> storageClass) {
        if (storageClass == null) {
            return null;
        }
        if (storageClass.isInstance(self)) {
            return self;
        }
        if (args != null) {
            for (Object arg : args) {
                if (storageClass.isInstance(arg)) {
                    return arg;
                }
            }
        }
        Object found = scanFieldsForInstance(self, storageClass);
        if (found != null) {
            return found;
        }
        if (args != null) {
            for (Object arg : args) {
                found = scanFieldsForInstance(arg, storageClass);
                if (found != null) {
                    return found;
                }
            }
        }
        try {
            for (Field f : storageClass.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || !storageClass.isAssignableFrom(f.getType())) {
                    continue;
                }
                f.setAccessible(true);
                Object v = f.get(null);
                if (storageClass.isInstance(v)) {
                    return v;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object scanFieldsForInstance(Object target, Class<?> storageClass) {
        if (target == null || target instanceof String || target instanceof Number
                || target instanceof Boolean || target.getClass().isPrimitive()) {
            return null;
        }
        for (Class<?> cls = target.getClass(); cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(target);
                    if (storageClass.isInstance(v)) {
                        return v;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static String summarizeParamTypes(Class<?>[] params) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(params[i].getSimpleName());
        }
        return sb.toString();
    }

    private static boolean isLikelyTalker(String s) {
        if (s == null) {
            return false;
        }
        String t = s.trim();
        if (t.isEmpty() || t.length() > 64) {
            return false;
        }
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c <= ' ' || c == '<' || c == '>' || c == '\r' || c == '\n') {
                return false;
            }
        }
        return true;
    }

    private static String findBestTalkerArg(List<Object> args) {
        String fallback = null;
        for (Object arg : args) {
            if (!(arg instanceof String)) {
                continue;
            }
            String s = ((String) arg).trim();
            if (!isLikelyTalker(s)) {
                continue;
            }
            if (s.endsWith("@chatroom") || s.endsWith("@im.chatroom")
                    || s.startsWith("wxid_") || s.endsWith("@openim")) {
                return s;
            }
            if (fallback == null) {
                fallback = s;
            }
        }
        return fallback;
    }

    private static boolean isSelfRevoke(List<Object> args, Object origMsg) {
        if (origMsg != null) {
            try {
                Long isSend = RecallTipWriter.readLongField(origMsg, "field_isSend");
                if (isSend != null && isSend.intValue() == 1) {
                    return true;
                }
                Long msgType = RecallTipWriter.readLongField(origMsg, "field_type");
                if (msgType != null) {
                    int t = msgType.intValue();
                    if (t == 10000 || t == 10002 || t == 268445456) {
                        return true;
                    }
                }
                String rawContent = RecallTipWriter.readStringField(origMsg, "field_content");
                if (containsSelfRevokeText(rawContent)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof String && containsSelfRevokeText((String) arg)) {
                    return true;
                }
                if (arg instanceof Map<?, ?>) {
                    for (Object val : ((Map<?, ?>) arg).values()) {
                        if (val instanceof String && containsSelfRevokeText((String) val)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean containsSelfRevokeText(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        String trimmed = s.trim();
        return trimmed.startsWith("你撤回了一条消息")
                || trimmed.startsWith("You recalled a message")
                || s.contains("<![CDATA[你撤回了一条消息")
                || s.contains("<![CDATA[You recalled a message")
                || s.contains("<replacemsg>你撤回了一条消息")
                || s.contains("<replacemsg>You recalled a message")
                || (s.contains("你撤回了一条消息") && !s.contains("\"你撤回了一条消息"));
    }

    boolean isInstalled() {
        return installed;
    }

    boolean isEnabled() {
        return enabled;
    }

    RecallTipWriter.Targets getTargets() {
        return targets;
    }

    Object getStorage() {
        return storage;
    }

    void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    String getTipTemplate() {
        return tipTemplate;
    }

    void setTipTemplate(String template) {
        this.tipTemplate = (template == null || template.trim().isEmpty())
                ? DEFAULT_TIP_TEMPLATE
                : template.trim();
    }

    private String buildTipDiagLine() {
        String state = storage != null
                ? "已就绪(insert=" + insertSigDesc + ", 成功=" + tipSuccessCount.get()
                + "/失败=" + tipFailCount.get() + ", 最近=" + lastTipDiag + ")"
                : tipStatus;
        return state;
    }

    String getStatusSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("防撤回状态：").append(installed ? "已挂载" : "未挂载").append('\n');
        sb.append("DexKit 桥接：").append(bridgeStatus).append('\n');
        sb.append("撤回入口：").append(revokeMethodDesc).append('\n');
        sb.append("灰字提示：").append(buildTipDiagLine()).append('\n');
        sb.append("已拦截撤回：").append(interceptedCount.get()).append(" 次（").append(lastIntercepted).append("）");
        if (lastError != null && !lastError.isEmpty()) {
            sb.append("\n最近错误：").append(lastError);
        }
        return sb.toString();
    }

    String getSanitizedStatusSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("防撤回状态：").append(installed ? "已挂载" : "未挂载").append('\n');
        sb.append("DexKit 桥接：").append(bridgeStatus).append('\n');
        sb.append("撤回入口：").append(revokeMethodDesc).append('\n');
        sb.append("灰字提示：").append(buildTipDiagLine()).append('\n');
        sb.append("已拦截撤回：").append(interceptedCount.get()).append(" 次");
        if (lastError != null && !lastError.isEmpty()) {
            sb.append("\n最近错误：").append(lastError);
        }
        return sb.toString();
    }

    private static boolean isLongType(Class<?> type) {
        return type == long.class || type == Long.class;
    }

    private boolean hookStorageCaptureOnce(
            XposedModule module, Set<Method> alreadyHooked, Method method, String id) {
        if (method == null || !alreadyHooked.add(method)) {
            return false;
        }
        try {
            XposedInterface.HookHandle handle = module.hook(method)
                    .setId(id)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self != null) {
                            onStorageCaptured(module, self, "hook");
                        }
                        return result;
                    });
            captureHandles.add(handle);
            return true;
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook storage capture on " + method.getName(), t);
            return false;
        }
    }

    private synchronized void releaseCaptureHooks() {
        for (XposedInterface.HookHandle handle : captureHandles) {
            try {
                handle.unhook();
            } catch (Throwable ignored) {
            }
        }
        captureHandles.clear();
    }

    synchronized void uninstall() {
        installed = false;
        storage = null;
        targets = null;
        storageCaptured.set(false);
        releaseCaptureHooks();
        for (XposedInterface.HookHandle handle : activeHandles) {
            try {
                handle.unhook();
            } catch (Throwable ignored) {
            }
        }
        activeHandles.clear();
    }
}
