package com.lsfusion.util;


import java.lang.reflect.*;

public class ReflectionUtils {
    public static Class findClass(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            throw new RuntimeException(e);
        }
    }

    public static Object getPrivateFieldValue(Object target, String fieldName) {
        return getPrivateFieldValue(target.getClass(), target, fieldName);
    }

    public static Object getPrivateFieldValue(Class clazz, Object target, String fieldName) {
        try {
            Field field = clazz.getDeclaredField(fieldName);
            field.setAccessible(true);
            return field.get(target);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    // Делалось, чтобы избежать необходимости подстраиваться под каждую версию Idea. В Ultimate версии некоторые классы,
    // в частности com.intellij.debugger.impl.DebuggerSession, компилируются без debug info, поэтому каждый раз приходилось
    // заново искать буквы, которые присваивались именам полей. Вместо этого ищем поля по классам.
    // Естественно, работает только до тех пор, пока в классе не больше одного поля заданного класса.
    public static Object getPrivateFieldValueByClass(Class clazz, Object target, Class fieldClass) {
        try {
            for (Field field : clazz.getDeclaredFields()) {
                if (field.getType() == fieldClass) {
                    field.setAccessible(true);
                    return field.get(target);
                }
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return null;
    }

    public static <T> T invokeMethod(Method method, Object object, Object... parameters) {
        try {
            return (T) method.invoke(object, parameters);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static Method getPrivateMethod(Class clazz, String methodName, Class<?>... parameterTypes) {
        try {
            return getPrivateMethodWithException(clazz, methodName, parameterTypes);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
    public static Method getPrivateMethodWithException(Class clazz, String methodName, Class<?>... parameterTypes) throws Exception {
        Method method = clazz.getDeclaredMethod(methodName, parameterTypes);
        method.setAccessible(true);
        return method;
    }
}