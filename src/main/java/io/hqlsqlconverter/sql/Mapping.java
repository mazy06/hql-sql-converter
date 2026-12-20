package io.hqlsqlconverter.sql;

import java.util.*;

/** Read side of the exported metamodel: from tables and columns back to entities and attributes. */
final class Mapping {
    record Attribute(String path, String type, Map<String, String> literals) {}

    static final class Entity {
        String name, className, table, parent, discriminator, discriminatorValue;
        boolean isAbstract;
        List<String> key;
        List<Map<String, Object>> props, collections;
    }

    private final Map<String, Entity> byClass = new LinkedHashMap<>();

    Mapping(List<Map<String, Object>> raw) {
        for (Map<String, Object> m : raw) {
            Entity e = new Entity();
            e.name = (String) m.get("name");
            e.className = (String) m.get("className");
            e.table = norm((String) m.get("table"));
            e.parent = (String) m.get("parent");
            e.discriminator = norm((String) m.get("discriminatorColumn"));
            e.discriminatorValue = (String) m.get("discriminatorValue");
            e.isAbstract = Boolean.TRUE.equals(m.get("abstract"));
            e.key = cols(m, "key");
            e.props = cast(m.get("props"));
            e.collections = cast(m.get("collections"));
            byClass.put(e.className, e);
        }
    }

    static String norm(String identifier) {
        return identifier == null ? null : identifier.replaceAll("[\"`\\[\\]]", "").toLowerCase(Locale.ROOT);
    }

    static List<String> cols(Map<String, Object> m, String key) {
        List<String> raw = cast(m.get(key));
        return raw == null ? List.of() : raw.stream().map(Mapping::norm).toList();
    }

    Entity get(String className) { return byClass.get(className); }

    /** With single-table inheritance several entities share a table: the top one wins. */
    Entity forTable(String table) {
        Entity found = null;
        for (Entity e : byClass.values()) {
            if (!table.equals(e.table)) continue;
            Entity parent = e.parent == null ? null : byClass.get(e.parent);
            if (parent == null || !table.equals(parent.table)) return e;
            if (found == null) found = e;
        }
        return found;
    }

    Entity forDiscriminator(Entity root, String value) {
        for (Entity e : byClass.values()) if (value.equals(e.discriminatorValue) && isA(e, root)) return e;
        return null;
    }

    boolean isA(Entity e, Entity ancestor) {
        for (Entity c = e; c != null; c = c.parent == null ? null : byClass.get(c.parent)) if (c == ancestor) return true;
        return false;
    }

    boolean related(Entity a, Entity b) { return isA(a, b) || isA(b, a); }

    /** Collections stored in a join table or a collection table. */
    List<Map.Entry<Entity, Map<String, Object>>> collectionsIn(String table) {
        List<Map.Entry<Entity, Map<String, Object>>> out = new ArrayList<>();
        for (Entity e : byClass.values()) for (Map<String, Object> c : e.collections) {
            if (!Boolean.TRUE.equals(c.get("oneToMany")) && table.equals(norm((String) c.get("table")))) out.add(Map.entry(e, c));
        }
        return out;
    }

    Attribute attribute(Entity e, String alias, String column) {
        Attribute a = own(e, alias, column, 0);
        if (a != null) return a;
        if (column.equals(e.discriminator)) {
            Map<String, String> types = new LinkedHashMap<>();
            for (Entity s : byClass.values()) if (s.discriminatorValue != null && isA(s, e)) types.put(s.discriminatorValue, s.name);
            return new Attribute("type(" + alias + ")", "discriminator", types);
        }
        int k = e.key.indexOf(column);
        if (k >= 0) {
            Entity root = e;
            while (root.parent != null && byClass.get(root.parent) != null) root = byClass.get(root.parent);
            if (root != e) return own(root, alias, root.key.get(k), 0);
        }
        for (Entity s : byClass.values()) {
            if (s == e || !isA(s, e)) continue;
            a = own(s, "treat(" + alias + " as " + s.name + ")", column, 0);
            if (a != null) return a;
        }
        return null;
    }

    private Attribute own(Entity e, String alias, String column, int depth) {
        for (boolean association : new boolean[]{false, true}) {
            for (Map<String, Object> p : e.props) {
                if ((p.get("target") != null) != association || Boolean.TRUE.equals(p.get("inverse"))) continue;
                int i = cols(p, "columns").indexOf(column);
                if (i < 0) continue;
                String path = alias + "." + p.get("path");
                if (!association) return new Attribute(path, (String) p.get("type"), cast(p.get("literals")));
                Entity target = byClass.get((String) p.get("target"));
                List<String> refs = cols(p, "targetColumns");
                Attribute nested = target == null || depth > 4 || i >= refs.size() ? null : own(target, path, refs.get(i), depth + 1);
                if (nested != null) return nested;
            }
        }
        return null;
    }

    /** Every column an entity select would read from its own table. */
    Set<String> columns(Entity e) {
        Set<String> out = new HashSet<>(e.key);
        for (Map<String, Object> p : e.props) if (!Boolean.TRUE.equals(p.get("inverse"))) out.addAll(cols(p, "columns"));
        return out;
    }

    @SuppressWarnings("unchecked")
    static <T> T cast(Object o) { return (T) o; }
}
