package com.wxhelper.lite;

import android.content.ContentValues;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;

final class RecallTipWriter {

    static final String ANCHOR_INSERT =
            "insert:%d talker:%s id:%d type:%d status:%d svrid:%d msgseq:%d flag:%d create:%d issend:%d lockforsync[%s,%d]";
    static final String ANCHOR_LOOKUP = "msgSvrId=?";
    static final String ANCHOR_MSG_ID = "msgId=?";

    private static final int TYPE_SYSTEM_TIP = 10000;
    private static final int STATUS_SYSTEM_TIP = 6;
    private static final int IS_SEND_SYSTEM_TIP = 0;

    private static final ConcurrentHashMap<Class<?>, Object> DB_FIELD_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Class<?>, Object> DO_NOTIFY_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Object> FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Object MISS_SENTINEL = new Object();

    static final class Targets {
        final Class<?> storageClass;
        final Method insertMethod;
        final Method insert1ParamMethod;
        final Method lookupMethod;
        final Method getByIdMethod;
        final Method updateMethod;
        final Class<?> msgInfoClass;
        final Method setTalker;
        final Method setContent;
        final Method setCreateTime;
        final Method setIsSend;
        final Method setType;
        final Method setStatus;
        final Method setTalkerId;
        final Method setMsgSeq;

        Targets(
                Class<?> storageClass,
                Method insertMethod,
                Method insert1ParamMethod,
                Method lookupMethod,
                Method getByIdMethod,
                Method updateMethod,
                Class<?> msgInfoClass,
                Method setTalker,
                Method setContent,
                Method setCreateTime,
                Method setIsSend,
                Method setType,
                Method setStatus,
                Method setTalkerId,
                Method setMsgSeq) {
            this.storageClass = storageClass;
            this.insertMethod = insertMethod;
            this.insert1ParamMethod = insert1ParamMethod;
            this.lookupMethod = lookupMethod;
            this.getByIdMethod = getByIdMethod;
            this.updateMethod = updateMethod;
            this.msgInfoClass = msgInfoClass;
            this.setTalker = setTalker;
            this.setContent = setContent;
            this.setCreateTime = setCreateTime;
            this.setIsSend = setIsSend;
            this.setType = setType;
            this.setStatus = setStatus;
            this.setTalkerId = setTalkerId;
            this.setMsgSeq = setMsgSeq;
        }
    }

    private RecallTipWriter() {
    }

    static Targets resolve(DexResolver resolver) {
        Method insertMethod = resolver.findMethodByString(ANCHOR_INSERT);
        if (insertMethod == null || insertMethod.getParameterCount() == 0) {
            return null;
        }

        Class<?> msgInfoClass = insertMethod.getParameterTypes()[0];
        Class<?> storageClass = insertMethod.getDeclaringClass();
        Method insert1ParamMethod = resolveInsert1ParamMethod(storageClass, msgInfoClass, insertMethod);
        Method lookupMethod = resolver.findMethodByShape(
                storageClass, ANCHOR_LOOKUP, msgInfoClass, String.class, long.class);
        Method getByIdMethod = resolver.findMethodByShape(
                storageClass, ANCHOR_MSG_ID, msgInfoClass, long.class);
        Method updateMethod = resolveUpdateMethod(resolver, storageClass, msgInfoClass);

        Method setTalker = resolver.findSetterForColumn(msgInfoClass, "field_talker", String.class);
        Method setContent = resolver.findSetterForColumn(msgInfoClass, "field_content", String.class);
        Method setCreateTime = resolver.findSetterForColumn(msgInfoClass, "field_createTime", long.class);
        Method setIsSend = resolver.findSetterForColumn(msgInfoClass, "field_isSend", int.class);
        Method setType = resolver.findSetterForColumn(msgInfoClass, "field_type", int.class);
        Method setStatus = resolver.findSetterForColumn(msgInfoClass, "field_status", int.class);
        Method setTalkerId = resolver.findSetterForColumn(msgInfoClass, "field_talkerId", int.class);
        Method setMsgSeq = resolver.findSetterForColumn(msgInfoClass, "field_msgSeq", long.class);

        if (setTalker == null || setContent == null || setCreateTime == null
                || setIsSend == null || setType == null || setStatus == null) {
            return null;
        }

        return new Targets(
                storageClass,
                insertMethod,
                insert1ParamMethod,
                lookupMethod,
                getByIdMethod,
                updateMethod,
                msgInfoClass,
                setTalker,
                setContent,
                setCreateTime,
                setIsSend,
                setType,
                setStatus,
                setTalkerId,
                setMsgSeq);
    }

    private static Method resolveInsert1ParamMethod(
            Class<?> storageClass, Class<?> msgInfoClass, Method primaryInsert) {
        if (primaryInsert.getParameterCount() == 1) {
            return primaryInsert;
        }
        for (Method m : storageClass.getDeclaredMethods()) {
            if (m.isBridge() || m.isSynthetic() || Modifier.isStatic(m.getModifiers())) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 1 && params[0] == msgInfoClass) {
                Class<?> ret = m.getReturnType();
                if (ret == long.class || ret == Long.class || ret == boolean.class || ret == Boolean.class) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    private static Method resolveUpdateMethod(
            DexResolver resolver, Class<?> storageClass, Class<?> msgInfoClass) {
        Class<?>[] returnTypes = new Class<?>[] { int.class, void.class, boolean.class };
        for (Class<?> ret : returnTypes) {
            Method m = resolver.findMethodByShape(
                    storageClass, ANCHOR_MSG_ID, ret, long.class, msgInfoClass);
            if (m != null) {
                return m;
            }
        }
        for (Class<?> ret : returnTypes) {
            Method m = resolver.findMethodByShape(
                    storageClass, ANCHOR_MSG_ID, ret, long.class, msgInfoClass, boolean.class);
            if (m != null) {
                return m;
            }
        }
        for (Method m : storageClass.getDeclaredMethods()) {
            if (m.isBridge() || m.isSynthetic()) {
                continue;
            }
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 2 && params[0] == long.class && params[1] == msgInfoClass) {
                Class<?> ret = m.getReturnType();
                if ((ret == int.class || ret == void.class || ret == boolean.class)
                        && Modifier.isPublic(m.getModifiers())) {
                    return m;
                }
            }
        }
        return null;
    }

    static Object lookupMsgInfo(Targets targets, Object storage, String talker, long msgSvrId) {
        if (targets == null || storage == null || targets.lookupMethod == null
                || talker == null || talker.isEmpty() || msgSvrId <= 0) {
            return null;
        }
        try {
            targets.lookupMethod.setAccessible(true);
            return targets.lookupMethod.invoke(storage, talker, msgSvrId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean insertTip(Targets targets, Object storage, String talker, long msgSvrId, String tipTemplate)
            throws Exception {
        Object origMsg = lookupMsgInfo(targets, storage, talker, msgSvrId);
        return insertTip(targets, storage, talker, msgSvrId, tipTemplate, origMsg, null);
    }

    static boolean insertTip(
            Targets targets,
            Object storage,
            String talker,
            long msgSvrId,
            String tipTemplate,
            Object preloadedOrigMsg,
            String[] diagOut) throws Exception {
        if (targets == null || storage == null || talker == null || talker.isEmpty()) {
            setDiag(diagOut, "skip(args)");
            return false;
        }

        String template = (tipTemplate == null || tipTemplate.trim().isEmpty())
                ? AntiRevokeHook.DEFAULT_TIP_TEMPLATE
                : tipTemplate;

        long tipTime = System.currentTimeMillis();
        String typeLabel = "";
        Integer talkerId = null;
        Long msgSeq = null;
        if (preloadedOrigMsg != null) {
            try {
                Long createTime = readLongField(preloadedOrigMsg, "field_createTime");
                if (createTime != null && createTime > 0) {
                    tipTime = createTime + 1L;
                }
                Long msgType = readLongField(preloadedOrigMsg, "field_type");
                if (msgType != null) {
                    typeLabel = describeMsgType(msgType.intValue());
                }
                Long tid = readLongField(preloadedOrigMsg, "field_talkerId");
                if (tid != null && tid > 0) {
                    talkerId = tid.intValue();
                }
                Long seq = readLongField(preloadedOrigMsg, "field_msgSeq");
                if (seq != null && seq > 0) {
                    msgSeq = seq;
                }
            } catch (Throwable ignored) {
            }
        }
        String tipText = template.replace("{type}", typeLabel);

        Constructor<?> ctor = targets.msgInfoClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object msgInfo = ctor.newInstance();

        targets.setTalker.invoke(msgInfo, talker);
        targets.setContent.invoke(msgInfo, tipText);
        targets.setCreateTime.invoke(msgInfo, tipTime);
        targets.setIsSend.invoke(msgInfo, IS_SEND_SYSTEM_TIP);
        targets.setType.invoke(msgInfo, TYPE_SYSTEM_TIP);
        targets.setStatus.invoke(msgInfo, STATUS_SYSTEM_TIP);
        if (targets.setTalkerId != null && talkerId != null) {
            try {
                targets.setTalkerId.invoke(msgInfo, talkerId);
            } catch (Throwable ignored) {
            }
        }
        if (targets.setMsgSeq != null && msgSeq != null) {
            try {
                targets.setMsgSeq.invoke(msgInfo, msgSeq);
            } catch (Throwable ignored) {
            }
        }

        Class<?>[] params = targets.insertMethod.getParameterTypes();
        targets.insertMethod.setAccessible(true);
        boolean ok = false;
        String methodTag = "fail(p=" + params.length + ")";

        try {
            if (params.length == 1) {
                ok = isInsertSuccess(targets.insertMethod.invoke(storage, msgInfo));
                if (ok) {
                    methodTag = "ok(insert1)";
                }
            } else if (params.length == 2 && isBoolType(params[1])) {
                ok = isInsertSuccess(targets.insertMethod.invoke(storage, msgInfo, false));
                if (ok) {
                    methodTag = "ok(insert2)";
                }
            } else if (params.length == 3 && isBoolType(params[1])) {
                if (isBoolType(params[2])) {
                    ok = isInsertSuccess(targets.insertMethod.invoke(storage, msgInfo, false, true));
                    if (!ok) {
                        ok = isInsertSuccess(targets.insertMethod.invoke(storage, msgInfo, false, false));
                    }
                    if (ok) {
                        methodTag = "ok(insert3b)";
                    }
                } else if (params[2] == int.class || params[2] == Integer.class) {
                    ok = isInsertSuccess(targets.insertMethod.invoke(storage, msgInfo, false, 0));
                    if (ok) {
                        methodTag = "ok(insert3i)";
                    }
                }
            }
        } catch (Throwable t) {
            methodTag = "err(" + t.getClass().getSimpleName() + ")";
        }

        if (!ok && targets.insert1ParamMethod != null && targets.insert1ParamMethod != targets.insertMethod) {
            try {
                ok = isInsertSuccess(targets.insert1ParamMethod.invoke(storage, msgInfo));
                if (ok) {
                    methodTag = "ok(insert1fb)";
                }
            } catch (Throwable ignored) {
            }
        }

        if (!ok) {
            if (fallbackDirectDbInsert(storage, talker, tipText, tipTime, talkerId, msgSeq)) {
                ok = true;
                methodTag = "ok(db)";
            }
        }

        if (ok) {
            invokeDoNotify(storage);
        }
        setDiag(diagOut, methodTag);
        return ok;
    }

    private static boolean fallbackDirectDbInsert(
            Object storage,
            String talker,
            String tipText,
            long tipTime,
            Integer talkerId,
            Long msgSeq) {
        Object db = findSqliteDb(storage);
        if (db == null) {
            return false;
        }
        Method insertDb = null;
        for (Method m : db.getClass().getMethods()) {
            Class<?>[] params = m.getParameterTypes();
            if (params.length == 3
                    && params[0] == String.class
                    && params[1] == String.class
                    && params[2] == ContentValues.class
                    && (m.getReturnType() == long.class || m.getReturnType() == Long.class)) {
                insertDb = m;
                break;
            }
        }
        if (insertDb == null) {
            return false;
        }
        ContentValues cv = new ContentValues();
        cv.put("talker", talker);
        cv.put("content", tipText);
        cv.put("createTime", tipTime);
        cv.put("isSend", IS_SEND_SYSTEM_TIP);
        cv.put("type", TYPE_SYSTEM_TIP);
        cv.put("status", STATUS_SYSTEM_TIP);
        if (talkerId != null && talkerId > 0) {
            cv.put("talkerId", talkerId);
        }
        if (msgSeq != null && msgSeq > 0) {
            cv.put("msgSeq", msgSeq);
        }
        try {
            insertDb.setAccessible(true);
            Object res = insertDb.invoke(db, "message", "msgId", cv);
            return res instanceof Number && ((Number) res).longValue() >= 0L;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void setDiag(String[] diagOut, String value) {
        if (diagOut != null && diagOut.length > 0) {
            diagOut[0] = value;
        }
    }

    private static boolean isBoolType(Class<?> type) {
        return type == boolean.class || type == Boolean.class;
    }

    private static boolean isInsertSuccess(Object result) {
        return !Boolean.FALSE.equals(result)
                && (!(result instanceof Number) || ((Number) result).longValue() >= 0L);
    }

    private static void invokeDoNotify(Object storage) {
        if (storage == null) {
            return;
        }
        Class<?> storageClass = storage.getClass();
        Object cached = DO_NOTIFY_CACHE.get(storageClass);
        if (cached == MISS_SENTINEL) {
            return;
        }
        if (cached instanceof Method) {
            try {
                ((Method) cached).invoke(storage);
            } catch (Throwable ignored) {
            }
            return;
        }
        for (Class<?> cls = storageClass; cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            try {
                Method m = cls.getDeclaredMethod("doNotify");
                m.setAccessible(true);
                if (DO_NOTIFY_CACHE.size() < 64) {
                    DO_NOTIFY_CACHE.put(storageClass, m);
                }
                m.invoke(storage);
                return;
            } catch (Throwable ignored) {
            }
        }
        if (DO_NOTIFY_CACHE.size() < 64) {
            DO_NOTIFY_CACHE.put(storageClass, MISS_SENTINEL);
        }
    }

    static Object findSqliteDb(Object storage) {
        if (storage == null) {
            return null;
        }
        Class<?> storageClass = storage.getClass();
        Object cached = DB_FIELD_CACHE.get(storageClass);
        if (cached == MISS_SENTINEL) {
            return null;
        }
        if (cached instanceof Field) {
            try {
                return ((Field) cached).get(storage);
            } catch (Throwable ignored) {
                return null;
            }
        }
        for (Class<?> cls = storageClass; cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                try {
                    f.setAccessible(true);
                    Object val = f.get(storage);
                    if (val == null || val instanceof String || val instanceof Number) {
                        continue;
                    }
                    for (Method m : val.getClass().getMethods()) {
                        Class<?>[] params = m.getParameterTypes();
                        if (params.length == 4
                                && params[0] == String.class
                                && params[1] == ContentValues.class
                                && params[2] == String.class
                                && params[3] == String[].class) {
                            if (DB_FIELD_CACHE.size() < 64) {
                                DB_FIELD_CACHE.put(storageClass, f);
                            }
                            return val;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (DB_FIELD_CACHE.size() < 64) {
            DB_FIELD_CACHE.put(storageClass, MISS_SENTINEL);
        }
        return null;
    }

    private static String describeMsgType(int type) {
        if (type == 1) {
            return "";
        }
        if (type == 3) {
            return "图片";
        }
        if (type == 34) {
            return "语音";
        }
        if (type == 43 || type == 62) {
            return "视频";
        }
        if (type == 47) {
            return "表情";
        }
        if (type == 48) {
            return "位置";
        }
        if (type == 42 || type == 66) {
            return "名片";
        }
        if (type == 49 || (type & 0xFFFF) == 49) {
            return "卡片/文件";
        }
        return "";
    }

    static Long readLongField(Object target, String fieldName) {
        Field f = resolveFieldCached(target.getClass(), fieldName);
        if (f == null) {
            return null;
        }
        try {
            Object v = f.get(target);
            if (v instanceof Number) {
                return ((Number) v).longValue();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static String readStringField(Object target, String fieldName) {
        Field f = resolveFieldCached(target.getClass(), fieldName);
        if (f == null) {
            return null;
        }
        try {
            Object v = f.get(target);
            if (v instanceof String) {
                return (String) v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Field resolveFieldCached(Class<?> startClass, String fieldName) {
        String key = startClass.getName() + "#" + fieldName;
        Object cached = FIELD_CACHE.get(key);
        if (cached == MISS_SENTINEL) {
            return null;
        }
        if (cached instanceof Field) {
            return (Field) cached;
        }
        for (Class<?> cls = startClass; cls != null && cls != Object.class; cls = cls.getSuperclass()) {
            try {
                Field f = cls.getDeclaredField(fieldName);
                f.setAccessible(true);
                if (FIELD_CACHE.size() < 512) {
                    FIELD_CACHE.put(key, f);
                }
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        if (FIELD_CACHE.size() < 512) {
            FIELD_CACHE.put(key, MISS_SENTINEL);
        }
        return null;
    }
}
