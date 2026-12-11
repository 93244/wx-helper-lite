package com.wxhelper.lite;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

final class RecallTipWriter {

    static final String ANCHOR_INSERT =
            "insert:%d talker:%s id:%d type:%d status:%d svrid:%d msgseq:%d flag:%d create:%d issend:%d lockforsync[%s,%d]";
    static final String ANCHOR_LOOKUP = "msgSvrId=?";
    static final String ANCHOR_MSG_ID = "msgId=?";

    private static final int TYPE_SYSTEM_TIP = 10000;
    private static final int STATUS_SYSTEM_TIP = 6;
    private static final int IS_SEND_SYSTEM_TIP = 0;

    static final class Targets {
        final Class<?> storageClass;
        final Method insertMethod;
        final Method lookupMethod;
        final Method getByIdMethod;
        final Class<?> msgInfoClass;
        final Method setTalker;
        final Method setContent;
        final Method setCreateTime;
        final Method setIsSend;
        final Method setType;
        final Method setStatus;

        Targets(
                Class<?> storageClass,
                Method insertMethod,
                Method lookupMethod,
                Method getByIdMethod,
                Class<?> msgInfoClass,
                Method setTalker,
                Method setContent,
                Method setCreateTime,
                Method setIsSend,
                Method setType,
                Method setStatus) {
            this.storageClass = storageClass;
            this.insertMethod = insertMethod;
            this.lookupMethod = lookupMethod;
            this.getByIdMethod = getByIdMethod;
            this.msgInfoClass = msgInfoClass;
            this.setTalker = setTalker;
            this.setContent = setContent;
            this.setCreateTime = setCreateTime;
            this.setIsSend = setIsSend;
            this.setType = setType;
            this.setStatus = setStatus;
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
        Method lookupMethod = resolver.findMethodByShape(
                storageClass, ANCHOR_LOOKUP, msgInfoClass, String.class, long.class);
        Method getByIdMethod = resolver.findMethodByShape(
                storageClass, ANCHOR_MSG_ID, msgInfoClass, long.class);

        Method setTalker = resolver.findSetterForColumn(msgInfoClass, "field_talker", String.class);
        Method setContent = resolver.findSetterForColumn(msgInfoClass, "field_content", String.class);
        Method setCreateTime = resolver.findSetterForColumn(msgInfoClass, "field_createTime", long.class);
        Method setIsSend = resolver.findSetterForColumn(msgInfoClass, "field_isSend", int.class);
        Method setType = resolver.findSetterForColumn(msgInfoClass, "field_type", int.class);
        Method setStatus = resolver.findSetterForColumn(msgInfoClass, "field_status", int.class);

        if (setTalker == null || setContent == null || setCreateTime == null
                || setIsSend == null || setType == null || setStatus == null) {
            return null;
        }

        return new Targets(
                storageClass,
                insertMethod,
                lookupMethod,
                getByIdMethod,
                msgInfoClass,
                setTalker,
                setContent,
                setCreateTime,
                setIsSend,
                setType,
                setStatus);
    }

    static boolean insertTip(Targets targets, Object storage, String talker, long msgSvrId, String tipTemplate)
            throws Exception {
        if (targets == null || storage == null || talker == null || talker.isEmpty()) {
            return false;
        }

        String template = (tipTemplate == null || tipTemplate.trim().isEmpty())
                ? AntiRevokeHook.DEFAULT_TIP_TEMPLATE
                : tipTemplate;

        long tipTime = System.currentTimeMillis();
        String typeLabel = "";
        if (targets.lookupMethod != null && msgSvrId > 0) {
            try {
                Object origMsg = targets.lookupMethod.invoke(storage, talker, msgSvrId);
                if (origMsg != null) {
                    Long createTime = readLongField(origMsg, "field_createTime");
                    if (createTime != null && createTime > 0) {
                        tipTime = createTime + 1L;
                    }
                    Long msgType = readLongField(origMsg, "field_type");
                    if (msgType != null) {
                        typeLabel = describeMsgType(msgType.intValue());
                    }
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

        Class<?>[] params = targets.insertMethod.getParameterTypes();
        if (params.length == 2 && (params[1] == boolean.class || params[1] == Boolean.class)) {
            targets.insertMethod.invoke(storage, msgInfo, false);
            return true;
        } else if (params.length == 1) {
            targets.insertMethod.invoke(storage, msgInfo);
            return true;
        }
        return false;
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

    private static Long readLongField(Object target, String fieldName) {
        Class<?> cls = target.getClass();
        while (cls != null && cls != Object.class) {
            try {
                Field f = cls.getDeclaredField(fieldName);
                f.setAccessible(true);
                Object v = f.get(target);
                if (v instanceof Number) {
                    return ((Number) v).longValue();
                }
                return null;
            } catch (NoSuchFieldException ignored) {
                cls = cls.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }
}
