package io.github.leset0ng.hyperpodsxl.hook;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Resolve the in-process Bluetooth singleton without treating a stopped service as a missing API. */
final class AdapterLookup {
    private AdapterLookup() {}

    static Object get(Class<?> type) throws ReflectiveOperationException {
        for (String name : new String[]{"getAdapterService", "deprecatedGetAdapterService"}) {
            Method method;
            try {
                method = type.getDeclaredMethod(name);
            } catch (NoSuchMethodException missing) {
                continue;
            }
            if (!Modifier.isStatic(method.getModifiers()) || method.getReturnType() != type) continue;
            if (!Modifier.isPublic(type.getModifiers()) || !Modifier.isPublic(method.getModifiers())) {
                method.setAccessible(true);
            }
            return method.invoke(null);
        }
        throw new NoSuchMethodException(type.getName() + " singleton getter");
    }
}
