package io.hqlsqlconverter.worker;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.*;

/** Writes the HQL of a Spring Data method such as findByNameAndStatus, as read by the project's own Spring Data. */
final class DerivedQuery {
    private static final String NAMES = "(find|read|get|query|search|stream|count|exists|delete|remove)\\w*?By(\\p{Lu}\\w*)?";
    private static final Set<String> NOT_VALUES = Set.of("Pageable", "Sort", "Limit", "ScrollPosition", "Class");

    private final Class<?> entity;
    private final String alias;
    private final Map<String, String> joins = new LinkedHashMap<>();
    private final StringBuilder from = new StringBuilder();
    private final Deque<String> parameters = new ArrayDeque<>();

    private DerivedQuery(Class<?> entity) {
        this.entity = entity;
        alias = entity.getSimpleName().substring(0, 1).toLowerCase(Locale.ROOT);
    }

    static boolean candidate(Method m) {
        return Modifier.isAbstract(m.getModifiers()) && !m.isBridge() && m.getName().matches(NAMES)
            && Arrays.stream(m.getAnnotations()).noneMatch(a -> a.annotationType().getSimpleName().matches("Query|NativeQuery|Procedure"));
    }

    /** HQL has no limit without an order in some versions, so the maximum of findFirst3By stays beside the query. */
    record Hql(String text, Integer limit) {}

    static Hql hql(Method m, Class<?> entity, ClassLoader cl) throws Exception {
        Class<?> type = Class.forName("org.springframework.data.repository.query.parser.PartTree", true, cl);
        return new DerivedQuery(entity).write(m, type.getConstructor(String.class, Class.class).newInstance(m.getName(), entity));
    }

    private Hql write(Method m, Object tree) throws Exception {
        for (Parameter p : m.getParameters()) if (!NOT_VALUES.contains(p.getType().getSimpleName())) parameters.add(name(p));
        from.append("from ").append(entityName(entity)).append(' ').append(alias);
        List<String> or = new ArrayList<>();
        for (Object group : (Iterable<?>) tree) {
            List<String> and = new ArrayList<>();
            for (Object part : (Iterable<?>) group) and.add(condition(part));
            if (!and.isEmpty()) or.add(String.join(" and ", and));
        }
        List<String> order = new ArrayList<>();
        for (Object o : (Iterable<?>) R.call(tree, "getSort")) {
            String p = path(R.call(o, "getProperty").toString(), false);
            order.add((Boolean.TRUE.equals(R.tryCall(o, "isIgnoreCase")) ? "lower(" + p + ")" : p) + (Boolean.TRUE.equals(R.call(o, "isAscending")) ? "" : " desc"));
        }
        boolean distinct = Boolean.TRUE.equals(R.call(tree, "isDistinct")), count = Boolean.TRUE.equals(R.call(tree, "isCountProjection")), exists = Boolean.TRUE.equals(R.tryCall(tree, "isExistsProjection"));
        String what = (distinct ? "distinct " : "") + (exists ? alias + ".id" : alias);
        Object max = R.tryCall(tree, "getMaxResults");
        return new Hql("select " + (count ? "count(" + what + ")" : what) + " " + from + (or.isEmpty() ? "" : " where " + String.join(" or ", or)) + (order.isEmpty() ? "" : " order by " + String.join(", ", order)),
            exists ? (Integer) 1 : (Integer) max);
    }

    private String condition(Object part) throws Exception {
        String type = ((Enum<?>) R.call(part, "getType")).name(), dotted = R.call(R.call(part, "getProperty"), "toDotPath").toString();
        Member leaf = member(dotted);
        boolean many = leaf != null && relation(leaf, "OneToMany", "ManyToMany", "ElementCollection");
        if (many && type.matches("(NOT_)?CONTAINING")) return ":" + next() + (type.startsWith("NOT") ? " not" : "") + " member of " + path(dotted, false);
        if (type.equals("IS_EMPTY") || type.equals("IS_NOT_EMPTY")) return path(dotted, false) + (type.equals("IS_EMPTY") ? " is empty" : " is not empty");
        String p = path(dotted, many);
        boolean ignore = !R.call(part, "shouldIgnoreCase").toString().equals("NEVER") && (leaf == null || type(leaf) == String.class);
        if (ignore) p = "upper(" + p + ")";
        return switch (type) {
            case "SIMPLE_PROPERTY" -> p + " = " + value(ignore, "", "");
            case "NEGATING_SIMPLE_PROPERTY" -> p + " <> " + value(ignore, "", "");
            case "BETWEEN" -> p + " between " + value(ignore, "", "") + " and " + value(ignore, "", "");
            case "LESS_THAN", "BEFORE" -> p + " < " + value(ignore, "", "");
            case "LESS_THAN_EQUAL" -> p + " <= " + value(ignore, "", "");
            case "GREATER_THAN", "AFTER" -> p + " > " + value(ignore, "", "");
            case "GREATER_THAN_EQUAL" -> p + " >= " + value(ignore, "", "");
            case "IS_NULL" -> p + " is null";
            case "IS_NOT_NULL" -> p + " is not null";
            case "LIKE" -> p + " like " + value(ignore, "", "");
            case "NOT_LIKE" -> p + " not like " + value(ignore, "", "");
            case "STARTING_WITH" -> p + " like " + value(ignore, "", "%");
            case "ENDING_WITH" -> p + " like " + value(ignore, "%", "");
            case "CONTAINING" -> p + " like " + value(ignore, "%", "%");
            case "NOT_CONTAINING" -> p + " not like " + value(ignore, "%", "%");
            case "IN" -> p + " in :" + next();
            case "NOT_IN" -> p + " not in :" + next();
            case "TRUE" -> p + " = true";
            case "FALSE" -> p + " = false";
            default -> throw new IllegalArgumentException("mot-clé non pris en charge : " + type);
        };
    }

    private String next() {
        if (parameters.isEmpty()) throw new IllegalArgumentException("il manque un paramètre à la méthode");
        return parameters.pop();
    }

    private String value(boolean upper, String before, String after) {
        String v = before + ":" + next() + after;
        return upper ? "upper(" + v + ")" : v;
    }

    // ---- Paths -----------------------------------------------------------------------------

    /** As Spring Data does, an optional association is reached with a left join, and its identifier without any join. */
    private String path(String dotted, boolean joinLeaf) {
        String[] steps = dotted.split("\\.");
        String here = alias;
        Class<?> type = entity;
        for (int i = 0; i < steps.length; i++) {
            Member m = find(type, steps[i]);
            boolean last = i == steps.length - 1, relation = m != null && relation(m, "ManyToOne", "OneToOne", "OneToMany", "ManyToMany", "ElementCollection");
            Class<?> target = m == null ? null : type(m);
            boolean toId = !last && i == steps.length - 2 && m != null && relation(m, "ManyToOne", "OneToOne") && find(target, steps[i + 1]) != null && relation(find(target, steps[i + 1]), "Id", "EmbeddedId");
            if (relation && (last ? joinLeaf : !toId)) here = join(here + "." + steps[i], steps[i], mandatory(m));
            else here += "." + steps[i];
            type = target;
        }
        return here;
    }

    private String join(String path, String step, boolean inner) {
        return joins.computeIfAbsent(path, k -> {
            String name = step;
            for (int n = 2; joins.containsValue(name) || name.equals(alias); n++) name = step + n;
            from.append(inner ? " join " : " left join ").append(path).append(' ').append(name);
            return name;
        });
    }

    private Member member(String dotted) {
        Member m = null;
        Class<?> type = entity;
        for (String s : dotted.split("\\.")) { m = type == null ? null : find(type, s); type = m == null ? null : type(m); }
        return m;
    }

    /** The field or the getter that carries the mapping. */
    private static Member find(Class<?> type, String name) {
        Member field = null;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method g : c.getDeclaredMethods()) if (g.getParameterCount() == 0 && g.getName().matches("(?i)(get|is)" + name) && persistent(g)) return g;
            if (field == null) try { field = c.getDeclaredField(name); } catch (NoSuchFieldException e) { /* look in the parent */ }
        }
        return field;
    }

    private static boolean persistent(Member m) { return Arrays.stream(((AnnotatedElement) m).getAnnotations()).anyMatch(a -> a.annotationType().getName().contains(".persistence.")); }

    /** Element type of a collection, otherwise the type itself. */
    private static Class<?> type(Member m) {
        Type t = m instanceof Field f ? f.getGenericType() : ((Method) m).getGenericReturnType();
        Class<?> raw = m instanceof Field f ? f.getType() : ((Method) m).getReturnType();
        if (t instanceof ParameterizedType p && (Collection.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw)) && p.getActualTypeArguments()[p.getActualTypeArguments().length - 1] instanceof Class<?> c) return c;
        return raw;
    }

    private static boolean relation(Member m, String... names) { return annotation(m, names) != null; }

    private static Annotation annotation(Member m, String... names) {
        return Arrays.stream(((AnnotatedElement) m).getAnnotations()).filter(a -> a.annotationType().getName().contains(".persistence.") && List.of(names).contains(a.annotationType().getSimpleName())).findFirst().orElse(null);
    }

    private static boolean mandatory(Member m) { return Boolean.FALSE.equals(R.tryCall(annotation(m, "ManyToOne", "OneToOne"), "optional")); }

    private static String name(Parameter p) {
        for (Annotation a : p.getAnnotations()) if (a.annotationType().getName().equals("org.springframework.data.repository.query.Param")) return R.tryCall(a, "value").toString();
        return p.getName();
    }

    private static String entityName(Class<?> type) {
        for (Annotation a : type.getAnnotations()) if (a.annotationType().getName().endsWith(".persistence.Entity")) { Object n = R.tryCall(a, "name"); if (n != null && !n.toString().isEmpty()) return n.toString(); }
        return type.getSimpleName();
    }
}
