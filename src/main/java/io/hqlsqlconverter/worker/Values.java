package io.hqlsqlconverter.worker;

import java.lang.reflect.*;
import java.math.*;
import java.time.*;
import java.util.*;

/** Text to Java value, and sample values used to locate parameters the user left empty. */
final class Values {
    private Values() {}

    static Object parse(String raw, Class<?> type) {
        String s = raw.trim();
        if (s.equalsIgnoreCase("null")) return null;
        boolean quoted = s.length() >= 2 && s.charAt(0) == '\'' && s.endsWith("'");
        if (quoted) s = s.substring(1, s.length() - 1).replace("''", "'");
        if (type == null || type == Object.class || type == Comparable.class || type == java.io.Serializable.class) return quoted ? s : guess(s);
        Class<?> t = R.box(type);
        try {
            if (t == String.class) return s;
            if (t == Integer.class) return Integer.valueOf(s);
            if (t == Long.class) return Long.valueOf(s.replaceAll("[lL]$", ""));
            if (t == Short.class) return Short.valueOf(s);
            if (t == Byte.class) return Byte.valueOf(s);
            if (t == Double.class) return Double.valueOf(s);
            if (t == Float.class) return Float.valueOf(s);
            if (t == BigDecimal.class || t == Number.class) return new BigDecimal(s);
            if (t == BigInteger.class) return new BigInteger(s);
            if (t == Boolean.class) {
                if (s.equals("1") || s.equalsIgnoreCase("true")) return true;
                if (s.equals("0") || s.equalsIgnoreCase("false")) return false;
                throw new IllegalArgumentException("true ou false attendu");
            }
            if (t == Character.class) return s.charAt(0);
            if (t == UUID.class) return UUID.fromString(s);
            if (t.isEnum()) {
                String name = s.substring(s.lastIndexOf('.') + 1);
                for (Object c : t.getEnumConstants()) if (((Enum<?>) c).name().equalsIgnoreCase(name)) return c;
                throw new IllegalArgumentException("valeurs possibles : " + Arrays.toString(t.getEnumConstants()));
            }
            if (t == LocalDate.class) return LocalDate.parse(s.substring(0, Math.min(10, s.length())));
            if (t == LocalTime.class) return LocalTime.parse(s);
            if (t == LocalDateTime.class) return dateTime(s);
            if (t == Instant.class) return offset(s).toInstant();
            if (t == OffsetDateTime.class) return offset(s);
            if (t == ZonedDateTime.class) return offset(s).toZonedDateTime();
            if (t == java.sql.Date.class) return java.sql.Date.valueOf(s.substring(0, 10));
            if (t == java.sql.Time.class) return java.sql.Time.valueOf(s);
            if (t == java.util.Date.class || t == java.sql.Timestamp.class) return java.sql.Timestamp.valueOf(dateTime(s));
            if (t == Calendar.class) return GregorianCalendar.from(dateTime(s).atZone(ZoneId.systemDefault()));
            if (t == byte[].class) return HexFormat.of().parseHex(s);
            for (String factory : List.of("parse", "fromString", "valueOf", "of")) {
                for (Method m : t.getMethods()) {
                    if (!m.getName().equals(factory) || !Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 1 || !t.isAssignableFrom(m.getReturnType())) continue;
                    Class<?> p = m.getParameterTypes()[0];
                    if (p.isAssignableFrom(String.class)) return m.invoke(null, s);
                    if (isSimple(p)) return m.invoke(null, parse(s, p));
                }
            }
            for (Constructor<?> c : t.getDeclaredConstructors()) {
                if (c.getParameterCount() == 1 && isSimple(c.getParameterTypes()[0])) {
                    c.setAccessible(true);
                    return c.newInstance(parse(s, c.getParameterTypes()[0]));
                }
            }
        } catch (RuntimeException | ReflectiveOperationException e) {
            String why = e instanceof InvocationTargetException i ? String.valueOf(i.getCause().getMessage()) : e.getMessage();
            throw new IllegalArgumentException("Valeur « " + raw + " » invalide pour le type " + t.getSimpleName() + " : " + why);
        }
        throw new IllegalArgumentException("Type non pris en charge : " + t.getName());
    }

    private static boolean isSimple(Class<?> c) {
        Class<?> b = R.box(c);
        return b == String.class || b == UUID.class || Number.class.isAssignableFrom(b);
    }

    private static LocalDateTime dateTime(String s) {
        String t = s.replace(' ', 'T');
        return t.length() == 10 ? LocalDate.parse(t).atStartOfDay() : t.matches(".*(Z|[+-]\\d\\d:?\\d\\d)$") ? OffsetDateTime.parse(t).toLocalDateTime() : LocalDateTime.parse(t);
    }

    private static OffsetDateTime offset(String s) {
        String t = s.replace(' ', 'T');
        return t.matches(".*T.*(Z|[+-]\\d\\d:?\\d\\d)$") ? OffsetDateTime.parse(t) : dateTime(s).atOffset(ZoneOffset.UTC);
    }

    private static Object guess(String s) {
        if (s.matches("-?\\d{1,9}")) return Integer.valueOf(s);
        if (s.matches("-?\\d{1,18}")) return Long.valueOf(s);
        if (s.matches("-?\\d+\\.\\d+")) return new BigDecimal(s);
        if (s.matches("(?i)true|false")) return Boolean.valueOf(s);
        if (s.matches("\\d{4}-\\d\\d-\\d\\d")) return LocalDate.parse(s);
        if (s.matches("\\d{4}-\\d\\d-\\d\\d[ T]\\d\\d:\\d\\d.*")) return dateTime(s);
        return s;
    }

    /** Two different values of a type. Falls back to null when the type cannot be built. */
    static Object sample(Class<?> type, boolean second) {
        if (type == null || type == Object.class) return second ? "b" : "a";
        Class<?> t = R.box(type);
        if (t.isEnum()) {
            Object[] c = t.getEnumConstants();
            return second ? (c.length > 1 ? c[1] : null) : c[0];
        }
        for (String candidate : second
                ? List.of("2", "false", "2002-02-02", "2002-02-02T02:02:02", "02:02:02", "00000000-0000-0000-0000-000000000002", "02", "b")
                : List.of("1", "true", "2001-01-01", "2001-01-01T01:01:01", "01:01:01", "00000000-0000-0000-0000-000000000001", "01", "a")) {
            try { return parse(candidate, t); } catch (RuntimeException ignored) { }
        }
        return null;
    }
}
