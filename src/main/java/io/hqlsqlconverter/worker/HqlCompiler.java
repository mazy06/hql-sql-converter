package io.hqlsqlconverter.worker;

import java.util.*;
import java.util.regex.*;

/** Runs HQL against the fake driver and returns the SQL, with values in place. */
final class HqlCompiler {
    private final HibernateBoot boot;
    private final Map<String, Class<?>> idTypes = new HashMap<>();

    private static final class Param {
        String name; Class<?> type; boolean list; boolean filter; String filterName; String text;
        Object value; Object alternative;
        String display() { return filter ? ":" + filterName + "." + name : (name.matches("\\d+") ? "?" : ":") + name; }
    }

    HqlCompiler(HibernateBoot boot) {
        this.boot = boot;
        for (Object pc : R.list(boot.metadata, "getEntityBindings")) {
            Class<?> entity = (Class<?>) R.tryCall(pc, "getMappedClass");
            Class<?> id = (Class<?>) R.tryCall(R.tryCall(R.tryCall(pc, "getIdentifier"), "getType"), "getReturnedClass");
            if (entity != null && id != null) idTypes.put(entity.getName(), id);
        }
    }

    Map<String, Object> compile(String text, String entity, Map<String, String> values, Map<String, Map<String, String>> filters,
                                String tenant, Integer limit, Integer offset) throws Exception {
        String prepared = prepare(text, entity);
        // Spring Data lets the wildcards sit around the parameter: move them into the value.
        Map<String, String[]> wildcards = new HashMap<>();
        Matcher like = Pattern.compile("(%?)([:?])(\\w+)(%?)").matcher(prepared);
        StringBuilder clean = new StringBuilder();
        while (like.find()) {
            boolean wild = !like.group(1).isEmpty() || !like.group(4).isEmpty();
            if (wild) wildcards.put(like.group(3), new String[]{like.group(1), like.group(4)});
            like.appendReplacement(clean, Matcher.quoteReplacement(wild ? like.group(2) + like.group(3) : like.group()));
        }
        String hql = like.appendTail(clean).toString();
        List<Param> params = new ArrayList<>();
        Object probe = open(tenant);
        try {
            for (var f : filters.entrySet()) for (var t : filterTypes(f.getKey()).entrySet()) {
                Param p = new Param();
                p.filter = true; p.filterName = f.getKey(); p.name = t.getKey(); p.type = t.getValue(); p.text = f.getValue().get(t.getKey());
                params.add(p);
            }
            describe(query(probe, hql), hql, params);
        } finally { close(probe); }
        for (Param p : params) if (!p.filter) p.text = values.get(p.name);

        for (Param p : params) {
            String[] w = p.filter ? null : wildcards.get(p.name);
            if (p.text == null || p.text.isBlank()) p.text = null;
            else if (w != null) p.text = w[0] + p.text + w[1];
        }
        List<FakeJdbc.Recorded> base = run(hql, params, filters.keySet(), tenant, limit, offset, null);
        SqlLiterals literals = new SqlLiterals(boot.db);
        List<List<String>> rendered = base.stream().map(r -> render(r, literals)).toList();

        // Change one empty parameter at a time: the binds that move are the ones it feeds.
        List<String> unresolved = new ArrayList<>();
        List<Param> missing = params.stream().filter(p -> p.text == null).toList();
        List<List<String>> reference = rendered.stream().map(List::copyOf).toList();
        for (Param p : missing) {
            boolean found = false;
            List<FakeJdbc.Recorded> changed;
            try { changed = run(hql, params, filters.keySet(), tenant, limit, offset, p); } catch (Exception e) { changed = List.of(); }
            for (int s = 0; s < base.size() && s < changed.size(); s++) {
                List<String> after = render(changed.get(s), literals);
                if (after.size() != reference.get(s).size()) continue;
                for (int i = 0; i < after.size(); i++) if (!after.get(i).equals(reference.get(s).get(i))) { rendered.get(s).set(i, p.display()); found = true; }
            }
            if (!found) unresolved.add(p.display());
        }

        List<String> sql = new ArrayList<>(), jdbc = new ArrayList<>();
        for (int s = 0; s < base.size(); s++) {
            jdbc.add(base.get(s).sql);
            sql.add(SqlLiterals.inline(base.get(s).sql, rendered.get(s)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sql", sql);
        out.put("jdbcSql", jdbc);
        out.put("hql", hql);
        List<Map<String, Object>> ps = new ArrayList<>();
        for (Param p : params) {
            if (p.filter) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", p.name);
            m.put("type", p.type == null ? "?" : p.type.getSimpleName());
            m.put("list", p.list);
            if (p.type != null && p.type.isEnum()) m.put("values", Arrays.stream(p.type.getEnumConstants()).map(c -> ((Enum<?>) c).name()).toList());
            ps.add(m);
        }
        out.put("params", ps);
        List<String> warnings = new ArrayList<>();
        if (!unresolved.isEmpty()) warnings.add("Position introuvable dans le SQL, une valeur d'exemple a pu rester : " + String.join(", ", unresolved));
        if (sql.size() > 1) warnings.add("Hibernate exécute plusieurs instructions pour cette requête ; certaines peuvent manquer car elles dépendent des données.");
        out.put("warnings", warnings);
        return out;
    }

    private static List<String> render(FakeJdbc.Recorded r, SqlLiterals l) {
        List<String> out = new ArrayList<>();
        int max = r.binds.isEmpty() ? 0 : r.binds.lastKey();
        for (int i = 1; i <= max; i++) out.add(l.literal(r.binds.get(i)));
        return out;
    }

    private List<FakeJdbc.Recorded> run(String hql, List<Param> params, Set<String> filters, String tenant, Integer limit, Integer offset, Param alt) throws Exception {
        Object session = open(tenant);
        try {
            for (Param p : params) {
                boolean second = p == alt;
                if (p.text == null) p.value = sample(session, p, second);
                else if (p.list) {
                    List<Object> items = new ArrayList<>();
                    for (String part : split(p.text)) items.add(convert(session, part, p.type));
                    p.value = items;
                } else p.value = convert(session, p.text, p.type);
            }
            for (String f : filters) {
                Object filter = R.call(session, "enableFilter", f);
                for (Param p : params) if (p.filter && p.filterName.equals(f)) R.call(filter, p.value instanceof Collection ? "setParameterList" : "setParameter", p.name, p.value);
            }
            Object q = query(session, hql);
            for (Param p : params) {
                if (p.filter) continue;
                Object key = p.name.matches("\\d+") ? (Object) Integer.valueOf(p.name) : p.name;
                R.call(q, p.list ? "setParameterList" : "setParameter", key, p.value);
            }
            if (offset != null) R.call(q, "setFirstResult", offset);
            if (limit != null) R.call(q, "setMaxResults", limit);
            boot.jdbc.reset();
            if (hql.stripLeading().matches("(?is)(update|delete|insert)\\b.*")) {
                R.call(session, "beginTransaction");
                R.call(q, "executeUpdate");
            } else R.call(q, "list");
            return List.copyOf(boot.jdbc.executed());
        } finally { close(session); }
    }

    private Object sample(Object session, Param p, boolean second) throws Exception {
        Class<?> id = p.type == null ? null : idTypes.get(p.type.getName());
        Object v = Values.sample(id != null ? id : p.type, second);
        if (id != null && v != null) v = reference(session, p.type, v);
        return p.list ? new ArrayList<>(Collections.singletonList(v)) : v;
    }

    private Object convert(Object session, String text, Class<?> type) throws Exception {
        Class<?> id = type == null ? null : idTypes.get(type.getName());
        Object v = Values.parse(text, id != null ? id : type);
        return id == null || v == null ? v : reference(session, type, v);
    }

    private static Object reference(Object session, Class<?> type, Object id) throws Exception {
        return R.call(session, "getReference", type, id);
    }

    private static List<String> split(String s) {
        List<String> out = new ArrayList<>();
        Matcher m = Pattern.compile("\\s*('(?:[^']|'')*'|[^,]+)\\s*(,|$)").matcher(s);
        while (m.find()) out.add(m.group(1).trim());
        return out;
    }

    private Object query(Object session, String hql) throws Exception {
        try { return R.call(session, "createQuery", hql); }
        catch (NoSuchMethodException e) {
            boolean mutation = hql.stripLeading().matches("(?is)(update|delete|insert)\\b.*");
            return mutation ? R.call(session, "createMutationQuery", hql) : R.call(session, "createSelectionQuery", hql, Object.class);
        }
    }

    private void describe(Object q, String hql, List<Param> params) {
        Map<String, Class<?>> types = new HashMap<>();
        // Hibernate 6+: the semantic tree knows the type each parameter is compared to.
        for (Object sp : R.list(R.tryCall(q, "getSqmStatement"), "getSqmParameters")) {
            String key = key(sp);
            for (String source : List.of("getAnticipatedType", "getExpressible", "getNodeType")) {
                Class<?> t = javaType(R.tryCall(sp, source));
                if (key != null && t != null && t != Object.class) { types.putIfAbsent(key, t); break; }
            }
        }
        Set<Object> seen = new LinkedHashSet<>(R.list(q, "getParameters"));
        TreeMap<String, Param> sorted = new TreeMap<>(Comparator.comparingInt((String n) -> n.matches("\\d+") ? Integer.parseInt(n) : position(hql, n)).thenComparing(n -> n));
        for (Object jp : seen) {
            Param p = new Param();
            p.name = key(jp);
            if (p.name == null) continue;
            p.type = types.get(p.name);
            if (p.type == null) p.type = (Class<?>) R.tryCall(jp, "getParameterType");
            if (p.type == null) p.type = javaType(R.tryCall(jp, "getHibernateType", "getExpectedType"));
            String ref = (p.name.matches("\\d+") ? "\\?" : ":") + p.name + "\\b";
            p.list = Pattern.compile("\\bin\\s*(\\(\\s*" + ref + "\\s*\\)|" + ref + ")", Pattern.CASE_INSENSITIVE).matcher(hql).find();
            if (p.list && p.type != null && Collection.class.isAssignableFrom(p.type)) p.type = null;
            sorted.put(p.name, p);
        }
        params.addAll(sorted.values());
    }

    private static int position(String hql, String name) {
        Matcher m = Pattern.compile(":" + Pattern.quote(name) + "\\b").matcher(hql);
        return m.find() ? m.start() : Integer.MAX_VALUE;
    }

    private static String key(Object p) {
        Object n = R.tryCall(p, "getName");
        if (n != null) return n.toString();
        Object i = R.tryCall(p, "getPosition");
        return i == null ? null : i.toString();
    }

    private static Class<?> javaType(Object t) {
        if (t == null) return null;
        if (t instanceof Class<?> c) return c;
        Object c = R.tryCall(t, "getReturnedClass");
        if (c == null) c = R.tryCall(R.tryCall(t, "getExpressibleJavaType"), "getJavaTypeClass");
        if (c == null) c = R.tryCall(t, "getBindableJavaType", "getJavaType");
        return c instanceof Class<?> k ? k : null;
    }

    private Object open(String tenant) throws Exception {
        if (tenant == null || tenant.isBlank()) {
            try { return R.call(boot.sessionFactory, "openSession"); }
            catch (Exception e) { if (!String.valueOf(e.getMessage()).contains("tenant")) throw e; tenant = "1"; }
        }
        Object options = R.call(boot.sessionFactory, "withOptions");
        Object javaType = R.tryCall(boot.sessionFactory, "getTenantIdentifierJavaType");
        Object id = tenant;
        if (javaType != null) id = R.call(javaType, "fromString", tenant);
        return R.call(R.call(options, "tenantIdentifier", id), "openSession");
    }

    private static void close(Object session) { R.tryCall(session, "clear"); R.tryCall(session, "close"); }

    List<Map<String, Object>> filters() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object name : R.list(boot.sessionFactory, "getDefinedFilterNames")) {
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("name", name.toString());
            Map<String, String> types = new LinkedHashMap<>();
            filterTypes(name.toString()).forEach((k, v) -> types.put(k, v == null ? "?" : v.getSimpleName()));
            f.put("params", types);
            out.add(f);
        }
        return out;
    }

    private Map<String, Class<?>> filterTypes(String filter) {
        Map<String, Class<?>> out = new LinkedHashMap<>();
        Object def;
        try { def = R.call(boot.sessionFactory, "getFilterDefinition", filter); }
        catch (Exception e) { throw new IllegalArgumentException("Filtre inconnu : " + filter); }
        for (Object p : R.list(def, "getParameterNames")) {
            Class<?> type = null;
            for (String m : List.of("getParameterJdbcMapping", "getParameterType")) {
                try {
                    Object t = R.call(def, m, p);
                    type = javaType(t);
                    if (type == null) type = javaType(R.tryCall(t, "getJavaTypeDescriptor", "getMappedJavaType"));
                    if (type != null) break;
                } catch (Exception | LinkageError ignored) { }
            }
            out.put(p.toString(), type);
        }
        return out;
    }

    /** Spring Data expressions are not HQL: resolve the entity name and turn the others into parameters. */
    static String prepare(String text, String entity) {
        String s = text.strip();
        while (s.endsWith(";")) s = s.substring(0, s.length() - 1).stripTrailing();
        if (entity != null) s = s.replaceAll("#\\{\\s*#entityName\\s*}", entity);
        Matcher m = Pattern.compile("[:?]#\\{[^}]*}").matcher(s);
        StringBuilder out = new StringBuilder();
        Map<String, String> names = new HashMap<>();
        while (m.find()) m.appendReplacement(out, names.computeIfAbsent(m.group().substring(1), k -> ":spel" + (names.size() + 1)));
        return m.appendTail(out).toString();
    }
}
