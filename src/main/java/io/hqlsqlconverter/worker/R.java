package io.hqlsqlconverter.worker;

import java.lang.reflect.*;
import java.util.*;

/** Small reflection helper: the worker never links against one particular Hibernate version. */
final class R {
    private R() {}

    static Object call(Object target, String name, Object... args) throws Exception {
        return invoke(target.getClass(), target, name, args);
    }

    static Object callStatic(Class<?> type, String name, Object... args) throws Exception {
        return invoke(type, null, name, args);
    }

    /** Calls the first zero-argument method that exists and succeeds, or returns null. */
    static Object tryCall(Object target, String... names) {
        if (target == null) return null;
        for (String n : names) {
            try { return call(target, n); } catch (Exception | LinkageError ignored) { }
        }
        return null;
    }

    static List<Object> list(Object target, String... names) {
        Object v = tryCall(target, names);
        List<Object> out = new ArrayList<>();
        if (v instanceof Iterator<?> it) it.forEachRemaining(out::add);
        else if (v instanceof Iterable<?> i) i.forEach(out::add);
        else if (v instanceof Map<?, ?> m) out.addAll(m.values());
        return out;
    }

    static Class<?> find(ClassLoader cl, String... names) {
        for (String n : names) {
            try { return Class.forName(n, false, cl); } catch (ClassNotFoundException | LinkageError ignored) { }
        }
        return null;
    }

    private static Object invoke(Class<?> type, Object target, String name, Object[] args) throws Exception {
        Method best = null;
        int bestScore = -1;
        for (Method m : methods(type)) {
            if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
            if (target == null && !Modifier.isStatic(m.getModifiers())) continue;
            int score = score(m.getParameterTypes(), args);
            if (score < 0) continue;
            if (Modifier.isPublic(m.getDeclaringClass().getModifiers())) score += 1;
            if (score > bestScore) { best = m; bestScore = score; }
        }
        if (best == null) throw new NoSuchMethodException(type.getName() + "." + name + "/" + args.length);
        if (!Modifier.isPublic(best.getDeclaringClass().getModifiers()) || !Modifier.isPublic(best.getModifiers())) best.setAccessible(true);
        try {
            return best.invoke(target, args);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception x) throw x;
            if (e.getCause() instanceof Error x) throw x;
            throw e;
        }
    }

    private static List<Method> methods(Class<?> type) {
        List<Method> out = new ArrayList<>(Arrays.asList(type.getMethods()));
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) if (!Modifier.isPublic(m.getModifiers())) out.add(m);
        }
        return out;
    }

    private static int score(Class<?>[] types, Object[] args) {
        int s = 0;
        for (int i = 0; i < types.length; i++) {
            Object a = args[i];
            if (a == null) { if (types[i].isPrimitive()) return -1; continue; }
            Class<?> t = box(types[i]);
            if (!t.isInstance(a)) return -1;
            s += t == a.getClass() ? 8 : t == Object.class ? 0 : 4;
        }
        return s;
    }

    static Class<?> box(Class<?> c) {
        return c.isPrimitive() ? MethodType(c) : c;
    }

    private static Class<?> MethodType(Class<?> c) {
        return java.lang.invoke.MethodType.methodType(c).wrap().returnType();
    }
}
