package com.wxhelper.lite;

import android.database.Cursor;
import android.util.Log;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

final class AntiRevokeHook {

    private static final String TAG = "WxHelperLite";
    private static final String ANCHOR_REVOKE = "doRevokeMsg xmlSrvMsgId=%d talker=%s isGet=%s";
    static final String DEFAULT_TIP_TEMPLATE = "对方尝试撤回了一条{type}消息（已防撤回）";

    private final List<XposedInterface.HookHandle> activeHandles = new ArrayList<>();
    private final List<XposedInterface.HookHandle> captureHandles = new ArrayList<>();
    private final AtomicInteger interceptedCount = new AtomicInteger(0);

    private volatile RecallTipWriter.Targets targets;
    private volatile Object storage;
    private volatile boolean installed;
    private volatile boolean enabled = true;
    private volatile String tipTemplate = DEFAULT_TIP_TEMPLATE;

    private volatile String bridgeStatus = "未初始化";
    private volatile String revokeMethodDesc = "未定位";
    private volatile String tipStatus = "未初始化";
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
                + "." + revokeMethod.getName() + "(" + paramTypes.length + "参)";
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
            this.tipStatus = "灰字提示不可用(仅保留原消息)";
            module.log(Log.WARN, TAG, "RecallTipWriter targets not resolved; will block revoke without grey tip");
        } else {
            this.tipStatus = "已解析，等待捕获 Storage";
            hookStorageCapture(module, resolvedTargets.insertMethod, "wx-helper-lite.storage-insert");
            if (resolvedTargets.lookupMethod != null) {
                hookStorageCapture(module, resolvedTargets.lookupMethod, "wx-helper-lite.storage-lookup");
            }
            if (resolvedTargets.getByIdMethod != null) {
                hookStorageCapture(module, resolvedTargets.getByIdMethod, "wx-helper-lite.storage-getid");
            }
            hookCursorStorageCaptures(module, resolvedTargets.storageClass);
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
                        String talker = null;
                        long msgSvrId = 0L;
                        if (talkerIndex >= 0 && talkerIndex < args.size() && args.get(talkerIndex) instanceof String) {
                            talker = (String) args.get(talkerIndex);
                        }
                        if (svrIdIndex >= 0 && svrIdIndex < args.size() && args.get(svrIdIndex) instanceof Number) {
                            msgSvrId = ((Number) args.get(svrIdIndex)).longValue();
                        }

                        interceptedCount.incrementAndGet();
                        lastIntercepted = "talker=" + talker + ", svrId=" + msgSvrId;
                        module.log(Log.INFO, TAG, "Intercepted revoke (" + interceptedCount.get() + ")");

                        try {
                            RecallTipWriter.Targets currentTargets = this.targets;
                            Object currentStorage = this.storage;
                            if (currentTargets != null && currentStorage != null
                                    && talker != null && !talker.isEmpty()) {
                                boolean inserted = RecallTipWriter.insertTip(
                                        currentTargets, currentStorage, talker, msgSvrId, this.tipTemplate);
                                module.log(Log.INFO, TAG, "Inserted anti-revoke tip=" + inserted);
                            }
                        } catch (Throwable t) {
                            this.lastError = "写灰字异常: " + t.getMessage();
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

    boolean isInstalled() {
        return installed;
    }

    boolean isEnabled() {
        return enabled;
    }

    private void hookCursorStorageCaptures(XposedModule module, Class<?> storageClass) {
        if (module == null || storageClass == null) {
            return;
        }
        int hooked = 0;
        for (Method m : storageClass.getDeclaredMethods()) {
            if (hooked >= 3) {
                break;
            }
            if (m.isBridge() || m.isSynthetic() || Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            if (!Cursor.class.isAssignableFrom(m.getReturnType())) {
                continue;
            }
            hooked++;
            hookStorageCapture(module, m, "wx-helper-lite.storage-cursor-" + hooked);
        }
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

    String getStatusSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("防撤回状态：").append(installed ? "已挂载" : "未挂载").append('\n');
        sb.append("DexKit 桥接：").append(bridgeStatus).append('\n');
        sb.append("撤回入口：").append(revokeMethodDesc).append('\n');
        sb.append("灰字提示：").append(tipStatus).append('\n');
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
        sb.append("灰字提示：").append(tipStatus).append('\n');
        sb.append("已拦截撤回：").append(interceptedCount.get()).append(" 次");
        if (lastError != null && !lastError.isEmpty()) {
            sb.append("\n最近错误：").append(lastError);
        }
        return sb.toString();
    }

    private static boolean isLongType(Class<?> type) {
        return type == long.class || type == Long.class;
    }

    private void hookStorageCapture(XposedModule module, Method method, String id) {
        if (method == null) {
            return;
        }
        try {
            XposedInterface.HookHandle handle = module.hook(method)
                    .setId(id)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        if (self != null && this.storage == null) {
                            this.storage = self;
                            this.tipStatus = "已就绪(Storage已捕获)";
                            module.log(Log.INFO, TAG, "Captured MsgInfoStorage: " + self.getClass().getName());
                            releaseCaptureHooks();
                        }
                        return chain.proceed();
                    });
            captureHandles.add(handle);
        } catch (Throwable t) {
            module.log(Log.WARN, TAG, "Failed to hook storage capture on " + method.getName(), t);
        }
    }

    private void releaseCaptureHooks() {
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
