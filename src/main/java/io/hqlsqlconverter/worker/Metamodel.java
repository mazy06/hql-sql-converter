package io.hqlsqlconverter.worker;

import java.util.*;

/** Exports the mapping (tables, columns, associations) as plain maps, for the SQL to HQL translator. */
final class Metamodel {
    private final HibernateBoot boot;
    private final Map<String, Object> persistentClasses = new LinkedHashMap<>();

    Metamodel(HibernateBoot boot) {
        this.boot = boot;
        for (Object pc : R.list(boot.metadata, "getEntityBindings")) persistentClasses.put(str(R.tryCall(pc, "getEntityName")), pc);
    }

    List<Map<String, Object>> export() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object pc : persistentClasses.values()) {
            try { out.add(entity(pc)); } catch (Exception | LinkageError e) { boot.warnings.add("Mapping incomplet : " + R.tryCall(pc, "getEntityName") + " (" + e + ")"); }
        }
        out.sort(Comparator.comparing(m -> m.get("name").toString()));
        return out;
    }

    private Map<String, Object> entity(Object pc) throws Exception {
        Map<String, Object> e = new LinkedHashMap<>();
        Object parent = R.tryCall(pc, "getSuperclass");
        e.put("name", str(R.tryCall(pc, "getJpaEntityName")));
        e.put("className", str(R.tryCall(pc, "getEntityName")));
        e.put("table", table(R.call(pc, "getTable")));
        e.put("parent", parent == null ? null : str(R.tryCall(parent, "getEntityName")));
        e.put("abstract", Boolean.TRUE.equals(R.tryCall(pc, "isAbstract")));
        Object disc = R.tryCall(pc, "getDiscriminator");
        e.put("discriminatorColumn", disc == null || columns(disc).isEmpty() ? null : columns(disc).get(0));
        e.put("discriminatorValue", str(R.tryCall(pc, "getDiscriminatorValue")));
        e.put("key", columns(R.call(pc, "getKey")));

        List<Map<String, Object>> props = new ArrayList<>(), collections = new ArrayList<>();
        Object id = R.tryCall(pc, "getIdentifierProperty");
        if (id != null) property("", id, props, collections);
        else for (Object p : properties(R.call(pc, "getIdentifier"))) property("", p, props, collections);
        for (Object p : R.list(pc, "getPropertyClosure", "getPropertyClosureIterator")) property("", p, props, collections);
        e.put("props", props);
        e.put("collections", collections);
        return e;
    }

    private void property(String prefix, Object p, List<Map<String, Object>> props, List<Map<String, Object>> collections) throws Exception {
        String path = prefix + R.call(p, "getName");
        Object value = R.call(p, "getValue");
        String kind = value.getClass().getSimpleName();
        if (path.contains("_identifierMapper") || path.startsWith("_") && kind.equals("Backref")) return;
        if (kind.equals("Component")) {
            for (Object child : properties(value)) property(path + ".", child, props, collections);
            return;
        }
        if (R.find(getClass().getClassLoader(), "org.hibernate.mapping.Collection").isInstance(value)) {
            collection(path, value, collections);
            return;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("columns", columns(value));
        m.put("table", table(R.tryCall(value, "getTable")));
        String target = str(R.tryCall(value, "getReferencedEntityName"));
        if (target != null) {
            m.put("target", target);
            String ref = str(R.tryCall(value, "getReferencedPropertyName"));
            boolean inverse = kind.equals("OneToOne") && columns(value).isEmpty() || kind.equals("OneToOne") && ref != null;
            m.put("targetColumns", inverse ? mappedBy(target, ref) : ref == null ? columns(R.call(persistentClasses.get(target), "getKey")) : referenced(target, ref));
            m.put("inverse", inverse);
            if (inverse) m.put("columns", ownerKey(p, value));
        } else {
            Class<?> type = (Class<?>) R.tryCall(R.tryCall(value, "getType"), "getReturnedClass");
            m.put("type", type == null ? "java.lang.Object" : type.getName());
            Map<String, String> literals = literals(R.tryCall(value, "getType"), type);
            if (!literals.isEmpty()) m.put("literals", literals);
        }
        props.add(m);
    }

    private List<String> ownerKey(Object property, Object value) {
        Object pc = R.tryCall(property, "getPersistentClass");
        return columns(R.tryCall(pc, "getKey"));
    }

    private List<String> mappedBy(String target, String ref) {
        return ref == null ? columns(R.tryCall(persistentClasses.get(target), "getKey")) : referenced(target, ref);
    }

    private List<String> referenced(String target, String property) {
        try {
            return columns(R.call(R.call(persistentClasses.get(target), "getReferencedProperty", property), "getValue"));
        } catch (Exception e) { return List.of(); }
    }

    private void collection(String path, Object value, List<Map<String, Object>> out) throws Exception {
        Object element = R.call(value, "getElement");
        String target = str(R.tryCall(element, "getReferencedEntityName"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("table", table(R.call(value, "getCollectionTable")));
        m.put("keyColumns", columns(R.call(value, "getKey")));
        String ref = str(R.tryCall(value, "getReferencedPropertyName"));
        Object owner = R.tryCall(value, "getOwner");
        m.put("ownerColumns", ref == null || owner == null ? columns(R.tryCall(owner, "getKey")) : referenced(str(R.tryCall(owner, "getEntityName")), ref));
        m.put("target", target);
        m.put("oneToMany", Boolean.TRUE.equals(R.tryCall(value, "isOneToMany")));
        m.put("elementColumns", columns(element));
        if (element.getClass().getSimpleName().equals("Component")) {
            List<Map<String, Object>> props = new ArrayList<>();
            for (Object child : properties(element)) property("", child, props, new ArrayList<>());
            m.put("props", props);
        } else if (target == null) {
            Object type = R.tryCall(element, "getType");
            Map<String, String> literals = literals(type, (Class<?>) R.tryCall(type, "getReturnedClass"));
            if (!literals.isEmpty()) m.put("literals", literals);
        } else m.put("targetColumns", columns(R.call(persistentClasses.get(target), "getKey")));
        out.add(m);
    }

    /** Asks Hibernate how each enum constant or boolean is written: works with names, ordinals and converters. */
    private Map<String, String> literals(Object type, Class<?> java) {
        Map<String, String> out = new LinkedHashMap<>();
        if (type == null || java == null) return out;
        Object[] values = java.isEnum() ? java.getEnumConstants() : java == Boolean.class || java == boolean.class ? new Object[]{true, false} : new Object[0];
        if (values.length == 0) return out;
        Object session = R.tryCall(boot.sessionFactory, "openSession");
        for (Object v : values) {
            try {
                FakeJdbc.Recorded r = new FakeJdbc.Recorded("");
                R.call(type, "nullSafeSet", boot.jdbc.probe(r), v, 0, session);
                FakeJdbc.Bind b = r.binds.get(0);
                if (b == null || b.isNull()) continue;
                out.put(String.valueOf(b.value()), v instanceof Enum<?> e ? java.getName() + "." + e.name() : v.toString());
            } catch (Exception | LinkageError ignored) { }
        }
        R.tryCall(session, "close");
        return out;
    }

    private static List<Object> properties(Object component) { return R.list(component, "getProperties", "getPropertyIterator"); }

    private static List<String> columns(Object value) {
        List<String> out = new ArrayList<>();
        for (Object c : R.list(value, "getColumns", "getColumnIterator")) {
            if (c.getClass().getSimpleName().equals("Column")) out.add(str(R.tryCall(c, "getName")));
        }
        return out;
    }

    private static String table(Object table) { return str(R.tryCall(table, "getName")); }

    private static String str(Object o) { return o == null ? null : o.toString(); }
}
