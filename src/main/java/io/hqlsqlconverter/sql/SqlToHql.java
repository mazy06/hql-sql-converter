package io.hqlsqlconverter.sql;

import io.hqlsqlconverter.sql.Mapping.*;
import java.util.*;
import java.util.regex.*;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.*;
import net.sf.jsqlparser.expression.operators.conditional.*;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.*;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.select.*;
import net.sf.jsqlparser.statement.update.*;
import net.sf.jsqlparser.util.deparser.ExpressionDeParser;

/** Rewrites SQL as HQL using the mapping. The caller is expected to have Hibernate check the result. */
public final class SqlToHql {
    public record Result(String hql, List<String> notes, Integer limit, Integer offset) {}

    private static final Set<String> RESERVED = Set.of("order", "group", "select", "from", "where", "join", "left", "right", "inner", "outer", "full", "on", "in",
            "is", "as", "by", "and", "or", "not", "set", "update", "delete", "case", "when", "then", "else", "end", "member", "object", "type", "treat", "with", "fetch",
            "index", "key", "value", "entry", "size", "limit", "offset", "union", "all", "exists", "user", "date", "time", "year", "month", "day", "class", "id", "version");

    /** What an alias of the SQL stands for. entity is null for derived tables and unknown tables. */
    private static final class Source {
        String hql, table;
        Entity entity;
        Set<String> derived;
        Map<String, Attribute> extra = new HashMap<>();
        boolean element;
    }

    private static final class Scope {
        final Scope parent;
        final Map<String, Source> sources = new LinkedHashMap<>();
        final Set<String> selectAliases = new HashSet<>();
        Scope(Scope parent) { this.parent = parent; }
    }

    private record Part(String type, FromItem item, List<Expression> on) {}

    private final Mapping mapping;
    private final int major;
    private final Set<String> notes = new LinkedHashSet<>();
    private final Map<String, Set<String>> ctes = new HashMap<>();
    private int positional;
    private Integer limit, offset;

    public SqlToHql(List<Map<String, Object>> entities, String hibernateVersion) {
        mapping = new Mapping(entities);
        major = Integer.parseInt(hibernateVersion.substring(0, hibernateVersion.indexOf('.')));
    }

    public Result translate(String sql) {
        Statement st;
        try { st = CCJSqlParserUtil.parse(clean(sql)); }
        catch (JSQLParserException e) {
            String why = String.valueOf(e.getCause() == null ? e.getMessage() : e.getCause().getMessage()).lines().limit(2).reduce((a, b) -> a + " " + b).orElse("");
            throw new IllegalArgumentException("SQL illisible : " + why);
        }
        String hql;
        if (st instanceof Select s) hql = select(s, null, true);
        else if (st instanceof Update u) hql = update(u);
        else if (st instanceof Delete d) hql = delete(d);
        else throw new IllegalArgumentException("Seuls SELECT, UPDATE et DELETE sont pris en charge : garde une requête native.");
        return new Result(hql, List.copyOf(notes), limit, offset);
    }

    private static String clean(String sql) {
        String s = sql.strip().replace("\\:", ":");
        while (s.endsWith(";")) s = s.substring(0, s.length() - 1).stripTrailing();
        Matcher m = Pattern.compile("'(?:[^']|'')*'|[:?]#\\{[^}]*}|\\$(\\d+)").matcher(s);
        StringBuilder out = new StringBuilder();
        Map<String, String> spel = new HashMap<>();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(m.group(1) != null ? "?" + m.group(1) : m.group().startsWith("'") ? m.group() : spel.computeIfAbsent(m.group().substring(1), k -> ":spel" + (spel.size() + 1))));
        return m.appendTail(out).toString();
    }

    // ---- statements -----------------------------------------------------------------------

    private String update(Update u) {
        Scope scope = new Scope(null);
        Source target = root(u.getTable(), scope);
        if (u.getFromItem() != null || present(u.getStartJoins()) || present(u.getJoins())) notes.add("UPDATE avec jointure : HQL ne le permet pas, réécris la condition avec EXISTS ou IN.");
        List<String> sets = new ArrayList<>();
        for (UpdateSet set : u.getUpdateSets()) {
            for (int i = 0; i < set.getColumns().size(); i++) {
                Column c = set.getColumns().get(i);
                Attribute a = attribute(c, scope);
                sets.add(expr(c, scope, null) + " = " + expr((Expression) set.getValues().get(i), scope, a));
            }
        }
        return "update " + name(target) + " " + target.hql + "\nset " + String.join(", ", sets) + (u.getWhere() == null ? "" : "\nwhere " + predicate(u.getWhere(), scope));
    }

    private String delete(Delete d) {
        Scope scope = new Scope(null);
        Source target = root(d.getTable(), scope);
        if (present(d.getUsingList()) || present(d.getJoins())) notes.add("DELETE avec jointure : HQL ne le permet pas, réécris la condition avec EXISTS ou IN.");
        return "delete from " + name(target) + " " + target.hql + (d.getWhere() == null ? "" : "\nwhere " + predicate(d.getWhere(), scope));
    }

    private static boolean present(List<?> l) { return l != null && !l.isEmpty(); }

    private Source root(Table t, Scope scope) {
        return source(t, scope);
    }

    private String select(Select s, Scope parent, boolean top) {
        StringBuilder out = new StringBuilder();
        if (s.getWithItemsList() != null) {
            if (major < 6) notes.add("WITH (CTE) n'existe qu'à partir d'Hibernate 6.2.");
            List<String> items = new ArrayList<>();
            for (WithItem w : s.getWithItemsList()) {
                String n = w.getAlias().getName();
                if (w.isRecursive()) notes.add("CTE récursive : HQL déduit la récursivité, vérifie le résultat.");
                ctes.put(Mapping.norm(n), outputs(w.getSelect()));
                Select body = w.getSelect();
                while (body instanceof ParenthesedSelect x) body = x.getSelect();
                items.add(n + " as (" + oneLine(select(body, null, false)) + ")");
            }
            out.append("with ").append(String.join(",\n", items)).append('\n');
        }
        Scope scope = new Scope(parent);
        if (s instanceof PlainSelect p) out.append(plain(p, scope));
        else if (s instanceof ParenthesedSelect p) out.append('(').append(select(p.getSelect(), parent, false)).append(')');
        else if (s instanceof SetOperationList l) {
            if (major < 6) notes.add("UNION / INTERSECT / EXCEPT n'existent qu'à partir d'Hibernate 6.");
            for (int i = 0; i < l.getSelects().size(); i++) {
                if (i > 0) out.append('\n').append(l.getOperations().get(i - 1).toString().toLowerCase(Locale.ROOT)).append('\n');
                out.append(select(l.getSelects().get(i), parent, false));
            }
        } else throw new IllegalArgumentException("Forme de SELECT non prise en charge : " + s);
        if (s.getOrderByElements() != null) {
            List<String> items = new ArrayList<>();
            for (OrderByElement o : s.getOrderByElements()) {
                items.add(expr(o.getExpression(), scope, null) + (o.isAsc() ? o.isAscDescPresent() ? " asc" : "" : " desc")
                        + (o.getNullOrdering() == null ? "" : o.getNullOrdering() == OrderByElement.NullOrdering.NULLS_FIRST ? " nulls first" : " nulls last"));
            }
            out.append("\norder by ").append(String.join(", ", items));
        }
        paging(s, scope, top, out);
        return out.toString();
    }

    private void paging(Select s, Scope scope, boolean top, StringBuilder out) {
        Expression max = s.getLimit() != null ? s.getLimit().getRowCount() : s.getFetch() != null ? s.getFetch().getExpression() : null;
        Expression skip = s.getLimit() != null && s.getLimit().getOffset() != null ? s.getLimit().getOffset() : s.getOffset() != null ? s.getOffset().getOffset() : null;
        if (max instanceof NullValue || max instanceof AllValue) max = null;
        if (max == null && skip == null) return;
        boolean ordered = present(s.getOrderByElements());
        if (major >= 6 && !ordered && !top) { out.append("\norder by 1"); ordered = true; }
        if (major >= 6 && ordered) {
            if (max != null) out.append("\nlimit ").append(expr(max, scope, null));
            if (skip != null) out.append("\noffset ").append(expr(skip, scope, null));
            return;
        }
        if (top) {
            if (max instanceof LongValue v) limit = (int) v.getValue();
            if (skip instanceof LongValue v) offset = (int) v.getValue();
        }
        notes.add((major < 6 ? "Hibernate 5 n'a pas de LIMIT en HQL" : "HQL n'accepte LIMIT qu'après un ORDER BY") + " : appelle " + (max == null ? "" : "setMaxResults(" + max + ")") + (skip == null ? "" : (max == null ? "" : " et ") + "setFirstResult(" + skip + ")") + ".");
    }

    private String plain(PlainSelect p, Scope scope) {
        String from = p.getFromItem() == null ? "" : from(p, scope);
        for (SelectItem<?> i : p.getSelectItems()) if (i.getAlias() != null) scope.selectAliases.add(Mapping.norm(i.getAlias().getName()));
        StringBuilder out = new StringBuilder("select ");
        if (p.getDistinct() != null) {
            out.append("distinct ");
            if (p.getDistinct().getOnSelectItems() != null) notes.add("DISTINCT ON n'existe pas en HQL : il a été réduit à DISTINCT.");
        }
        out.append(String.join(", ", items(p, scope)));
        if (!from.isEmpty()) out.append("\nfrom ").append(from);
        if (p.getWhere() != null) out.append("\nwhere ").append(predicate(p.getWhere(), scope));
        if (p.getGroupBy() != null) {
            List<String> g = new ArrayList<>();
            for (Object e : p.getGroupBy().getGroupByExpressionList()) g.add(expr((Expression) e, scope, null));
            out.append("\ngroup by ").append(String.join(", ", g));
            if (!p.getGroupBy().getGroupingSets().isEmpty()) notes.add("GROUPING SETS ignoré.");
        }
        if (p.getHaving() != null) out.append("\nhaving ").append(predicate(p.getHaving(), scope));
        if (p.getForMode() != null) notes.add("FOR " + p.getForMode().getValue() + " retiré : utilise setLockMode(LockModeType.PESSIMISTIC_WRITE) ou @Lock.");
        return out.toString();
    }

    private List<String> items(PlainSelect p, Scope scope) {
        // Reading every column of an entity means reading the entity.
        Map<Source, Set<String>> read = new HashMap<>();
        for (SelectItem<?> i : p.getSelectItems()) {
            if (i.getExpression() instanceof Column c) { Source s = owner(c, scope); if (s != null && s.entity != null) read.computeIfAbsent(s, k -> new HashSet<>()).add(Mapping.norm(c.getColumnName())); }
        }
        Set<Source> whole = new HashSet<>(), done = new HashSet<>();
        read.forEach((s, cols) -> { if (cols.size() > 1 && cols.containsAll(mapping.columns(s.entity))) whole.add(s); });
        List<String> out = new ArrayList<>();
        for (SelectItem<?> i : p.getSelectItems()) {
            Expression e = i.getExpression();
            if (e instanceof AllTableColumns t) {
                Source s = find(Mapping.norm(t.getTable().getName()), scope);
                out.add(s == null ? t.toString() : s.hql);
            } else if (e instanceof AllColumns) {
                scope.sources.values().stream().map(s -> s.hql).distinct().forEach(out::add);
            } else {
                Source s = e instanceof Column c ? owner(c, scope) : null;
                if (s != null && whole.contains(s)) { if (done.add(s)) out.add(s.hql); continue; }
                String alias = i.getAlias() == null ? "" : " as " + safe(i.getAlias().getName());
                out.add(expr(e, scope, null) + alias);
            }
        }
        return out;
    }

    // ---- from and joins -------------------------------------------------------------------

    private String from(PlainSelect p, Scope scope) {
        List<Part> parts = new ArrayList<>();
        flatten("from", p.getFromItem(), List.of(), parts);
        if (p.getJoins() != null) for (Join j : p.getJoins()) {
            String type = j.isSimple() ? "," : j.isCross() ? "cross join" : j.isLeft() ? "left join" : j.isRight() ? "right join" : j.isFull() ? "full join" : "join";
            List<Expression> on = new ArrayList<>();
            for (Expression e : j.getOnExpressions()) conjuncts(e, on);
            if (j.isNatural()) notes.add("NATURAL JOIN : ajoute la condition de jointure à la main.");
            if (!j.getUsingColumns().isEmpty()) {
                FromItem previous = parts.get(parts.size() - 1).item();
                for (Column c : j.getUsingColumns()) on.add(new EqualsTo(new Column(new Table(label(previous)), c.getColumnName()), new Column(new Table(label(j.getFromItem())), c.getColumnName())));
            }
            flatten(type, j.getFromItem(), on, parts);
        }
        startWithEntity(parts);

        StringBuilder out = new StringBuilder();
        Set<Part> consumed = new HashSet<>();
        for (int i = 0; i < parts.size(); i++) {
            Part part = parts.get(i);
            if (consumed.contains(part)) continue;
            if (part.item() instanceof Table t && mapping.forTable(Mapping.norm(t.getName())) == null && !ctes.containsKey(Mapping.norm(t.getName()))) {
                String joined = joinTable(part, t, parts.subList(i + 1, parts.size()), consumed, scope);
                if (joined != null) { out.append("\n  ").append(joined); continue; }
            }
            Source s = source(part.item(), scope);
            String target = s.derived != null && !(part.item() instanceof Table) ? "(" + select(((ParenthesedSelect) part.item()).getSelect(), part.item() instanceof LateralSubSelect ? scope : null, false) + ")" : name(s);
            if (part.type().equals("from")) { out.append(target).append(' ').append(s.hql); continue; }
            if (part.type().equals(",")) { out.append(", ").append(target).append(' ').append(s.hql); continue; }
            List<Expression> rest = new ArrayList<>(part.on());
            String path = s.entity == null ? null : association(s, rest, scope);
            out.append("\n  ").append(rest.isEmpty() && path == null && part.type().equals("join") ? "cross join" : part.type()).append(' ').append(path == null ? target : path).append(' ').append(s.hql);
            if (path == null && major < 6 && part.type().matches("(right|full).*")) notes.add("Jointure " + part.type() + " entre entités : à vérifier avec Hibernate 5.");
            on(out, rest, scope);
        }
        return out.toString();
    }

    private void on(StringBuilder out, List<Expression> rest, Scope scope) {
        if (!rest.isEmpty()) out.append(" on ").append(String.join(" and ", rest.stream().map(e -> predicate(e, scope)).toList()));
    }

    /** "left join (link l join b on ...)" is how Hibernate 6 writes a many-to-many. */
    private void flatten(String type, FromItem item, List<Expression> on, List<Part> out) {
        if (!(item instanceof ParenthesedFromItem g)) { out.add(new Part(type, item, on)); return; }
        flatten(type, g.getFromItem(), on, out);
        boolean link = g.getFromItem() instanceof Table t && mapping.forTable(Mapping.norm(t.getName())) == null;
        if (!link && type.startsWith("left")) notes.add("Jointures entre parenthèses aplaties : vérifie les lignes sans correspondance.");
        if (g.getJoins() != null) for (Join j : g.getJoins()) {
            List<Expression> inner = new ArrayList<>();
            for (Expression e : j.getOnExpressions()) conjuncts(e, inner);
            flatten(type.equals("from") ? j.isLeft() ? "left join" : "join" : type, j.getFromItem(), inner, out);
        }
    }

    /** HQL cannot start from a join table: begin with the first entity joined to it. */
    private void startWithEntity(List<Part> parts) {
        if (!(parts.get(0).item() instanceof Table t) || mapping.forTable(Mapping.norm(t.getName())) != null || mapping.collectionsIn(Mapping.norm(t.getName())).isEmpty()) return;
        for (int i = 1; i < parts.size(); i++) {
            Part p = parts.get(i);
            if (!p.type().equals("join") || !(p.item() instanceof Table e) || mapping.forTable(Mapping.norm(e.getName())) == null) continue;
            Part link = new Part("join", parts.get(0).item(), p.on());
            parts.remove(i);
            parts.set(0, new Part("from", p.item(), List.of()));
            parts.add(1, link);
            return;
        }
    }

    private String joinTable(Part link, Table t, List<Part> following, Set<Part> consumed, Scope scope) {
        String linkAlias = Mapping.norm(label(t));
        for (var entry : mapping.collectionsIn(Mapping.norm(t.getName()))) {
            Map<String, Object> c = entry.getValue();
            List<String> keys = Mapping.cols(c, "keyColumns"), owners = Mapping.cols(c, "ownerColumns");
            for (Source a : List.copyOf(scope.sources.values())) {
                if (a.entity == null || !mapping.isA(a.entity, entry.getKey())) continue;
                List<Expression> rest = new ArrayList<>(link.on());
                if (!match(rest, a, owners, linkAlias, keys, scope)) continue;

                Source s = new Source();
                s.table = Mapping.norm(t.getName());
                List<Expression> more = new ArrayList<>();
                List<String> elements = Mapping.cols(c, "elementColumns");
                String alias = label(t);
                if (c.get("target") != null) {
                    s.entity = mapping.get((String) c.get("target"));
                    for (Part p : following) {
                        if (!(p.item() instanceof Table b) || mapping.forTable(Mapping.norm(b.getName())) == null || !mapping.related(mapping.forTable(Mapping.norm(b.getName())), s.entity)) continue;
                        Source probe = new Source();
                        probe.entity = s.entity;
                        Scope local = new Scope(scope);
                        local.sources.put(Mapping.norm(label(b)), probe);
                        List<Expression> bRest = new ArrayList<>(p.on());
                        if (!match(bRest, probe, Mapping.cols(c, "targetColumns"), linkAlias, elements, local)) continue;
                        alias = label(b);
                        scope.sources.put(Mapping.norm(alias), s);
                        more.addAll(bRest);
                        consumed.add(p);
                        break;
                    }
                }
                s.hql = unique(alias, scope);
                for (int i = 0; i < keys.size(); i++) s.extra.put(keys.get(i), mapping.attribute(a.entity, a.hql, owners.get(i)));
                if (s.entity != null) {
                    List<String> refs = Mapping.cols(c, "targetColumns");
                    for (int i = 0; i < elements.size(); i++) s.extra.put(elements.get(i), mapping.attribute(s.entity, s.hql, refs.get(i)));
                } else if (c.get("props") != null) {
                    s.element = true;
                    for (Map<String, Object> p : Mapping.<List<Map<String, Object>>>cast(c.get("props"))) for (String col : Mapping.cols(p, "columns"))
                        s.extra.put(col, new Attribute(s.hql + "." + p.get("path"), (String) p.get("type"), Mapping.cast(p.get("literals"))));
                } else {
                    s.element = true;
                    for (String col : elements) s.extra.put(col, new Attribute(s.hql, null, Mapping.cast(c.get("literals"))));
                }
                scope.sources.put(linkAlias, s);
                rest.addAll(more);
                StringBuilder out = new StringBuilder((link.type().equals(",") ? "join" : link.type()) + " " + a.hql + "." + c.get("path") + " " + s.hql);
                on(out, rest, scope);
                return out.toString();
            }
        }
        return null;
    }

    /** Finds the association equivalent to the ON condition and removes the conditions it covers. */
    private String association(Source b, List<Expression> on, Scope scope) {
        String alias = scope.sources.entrySet().stream().filter(e -> e.getValue() == b).map(Map.Entry::getKey).findFirst().orElseThrow();
        for (Source a : scope.sources.values()) {
            if (a == b || a.entity == null) continue;
            for (Map<String, Object> p : a.entity.props) {
                Entity target = p.get("target") == null ? null : mapping.get((String) p.get("target"));
                if (target == null || !mapping.related(target, b.entity)) continue;
                if (match(on, a, Mapping.cols(p, "columns"), alias, Mapping.cols(p, "targetColumns"), scope)) return path(a, b, p, target);
            }
            for (Map<String, Object> c : a.entity.collections) {
                Entity target = c.get("target") == null ? null : mapping.get((String) c.get("target"));
                if (target == null || !Boolean.TRUE.equals(c.get("oneToMany")) || !mapping.related(target, b.entity)) continue;
                if (match(on, a, Mapping.cols(c, "ownerColumns"), alias, Mapping.cols(c, "keyColumns"), scope)) return path(a, b, c, target);
            }
        }
        return null;
    }

    private String path(Source a, Source b, Map<String, Object> p, Entity target) {
        String path = a.hql + "." + p.get("path");
        if (b.entity != target && mapping.isA(b.entity, target) && !Objects.equals(b.entity.table, target.table)) return "treat(" + path + " as " + b.entity.name + ")";
        b.entity = target;
        return path;
    }

    private boolean match(List<Expression> on, Source a, List<String> left, String alias, List<String> right, Scope scope) {
        if (left.isEmpty() || left.size() != right.size()) return false;
        List<Expression> used = new ArrayList<>();
        for (int i = 0; i < left.size(); i++) {
            Expression hit = null;
            for (Expression e : on) {
                if (e instanceof EqualsTo eq && eq.getLeftExpression() instanceof Column x && eq.getRightExpression() instanceof Column y
                        && (is(x, a, left.get(i), scope) && named(y, alias, right.get(i)) || is(y, a, left.get(i), scope) && named(x, alias, right.get(i)))) { hit = e; break; }
            }
            if (hit == null) return false;
            used.add(hit);
        }
        on.removeAll(used);
        return true;
    }

    private boolean is(Column c, Source s, String column, Scope scope) { return column.equals(Mapping.norm(c.getColumnName())) && c.getTable() != null && find(Mapping.norm(c.getTable().getName()), scope) == s; }

    private static boolean named(Column c, String alias, String column) {
        return column.equals(Mapping.norm(c.getColumnName())) && c.getTable() != null && alias.equals(Mapping.norm(c.getTable().getName()));
    }

    private static void conjuncts(Expression e, List<Expression> out) {
        if (e instanceof AndExpression a) { conjuncts(a.getLeftExpression(), out); conjuncts(a.getRightExpression(), out); }
        else if (e instanceof ParenthesedExpressionList<?> l && l.size() == 1) conjuncts(l.get(0), out);
        else if (e instanceof Parenthesis p) conjuncts(p.getExpression(), out);
        else if (e != null) out.add(e);
    }

    private static String label(FromItem f) { return f.getAlias() != null ? f.getAlias().getName() : f instanceof Table t ? t.getName() : "t"; }

    private Source source(FromItem item, Scope scope) {
        Source s = new Source();
        if (item instanceof Table t) {
            s.table = Mapping.norm(t.getName());
            s.derived = ctes.get(s.table);
            if (s.derived == null) {
                s.entity = mapping.forTable(s.table);
                if (s.entity == null) notes.add("Table « " + t.getName() + " » : aucune entité ne la mappe" + (mapping.collectionsIn(s.table).isEmpty() ? "." : " (table de jointure, passe par la collection)."));
            }
        } else if (item instanceof ParenthesedSelect p) {
            if (major < 6) notes.add("Sous-requête dans FROM : possible seulement à partir d'Hibernate 6.1.");
            s.derived = outputs(p.getSelect());
        } else throw new IllegalArgumentException("Une fonction dans FROM n'a pas d'équivalent HQL, garde une requête native : " + item);
        String alias = item.getAlias() != null ? item.getAlias().getName() : s.entity != null ? initials(s.entity.name) : label(item);
        s.hql = unique(alias, scope);
        scope.sources.put(Mapping.norm(label(item)), s);
        return s;
    }

    private static String initials(String entity) {
        String caps = entity.replaceAll("[^A-Z]", "").toLowerCase(Locale.ROOT);
        return caps.isEmpty() ? entity.substring(0, 1).toLowerCase(Locale.ROOT) : caps;
    }

    private static String safe(String alias) {
        String a = alias.replaceAll("[\"`\\[\\]]", "").replaceAll("\\W", "_");
        return RESERVED.contains(a.toLowerCase(Locale.ROOT)) ? a + "_" : a;
    }

    private static String unique(String alias, Scope scope) {
        String base = safe(alias), out = base;
        Set<String> used = new HashSet<>();
        for (Scope s = scope; s != null; s = s.parent) s.sources.values().forEach(x -> { if (x.hql != null) used.add(x.hql.toLowerCase(Locale.ROOT)); });
        for (int i = 2; used.contains(out.toLowerCase(Locale.ROOT)); i++) out = base + i;
        return out;
    }

    private static Set<String> outputs(Select s) {
        Set<String> out = new HashSet<>();
        Select x = s;
        while (x instanceof ParenthesedSelect p) x = p.getSelect();
        if (x instanceof SetOperationList l) return outputs(l.getSelects().get(0));
        if (x instanceof PlainSelect p) for (SelectItem<?> i : p.getSelectItems()) {
            if (i.getAlias() != null) out.add(Mapping.norm(i.getAlias().getName()));
            else if (i.getExpression() instanceof Column c) out.add(Mapping.norm(c.getColumnName()));
        }
        return out;
    }

    private static String name(Source s) { return s.entity != null ? s.entity.name : s.table; }

    private static String oneLine(String hql) {
        return Pattern.compile("('(?:[^']|'')*')|\\s*\\n\\s*").matcher(hql).replaceAll(m -> m.group(1) == null ? " " : Matcher.quoteReplacement(m.group(1)));
    }

    // ---- expressions ----------------------------------------------------------------------

    private static Source find(String alias, Scope scope) {
        for (Scope s = scope; s != null; s = s.parent) {
            if (s.sources.containsKey(alias)) return s.sources.get(alias);
            for (Source x : s.sources.values()) if (alias.equals(x.table)) return x;
        }
        return null;
    }

    private Source owner(Column c, Scope scope) {
        if (c.getTable() != null && c.getTable().getName() != null) return find(Mapping.norm(c.getTable().getName()), scope);
        String n = Mapping.norm(c.getColumnName());
        for (Scope s = scope; s != null; s = s.parent) {
            List<Source> hits = new ArrayList<>();
            for (Source x : new LinkedHashSet<>(s.sources.values())) if (attribute(x, n) != null) hits.add(x);
            if (hits.size() > 1) notes.add("Colonne « " + c.getColumnName() + " » ambiguë : " + hits.get(0).hql + " a été choisi.");
            if (!hits.isEmpty()) return hits.get(0);
        }
        return null;
    }

    private Attribute attribute(Source s, String column) {
        if (s.extra.get(column) != null) return s.extra.get(column);
        if (s.entity != null) return mapping.attribute(s.entity, s.hql, column);
        return s.derived != null && s.derived.contains(column) ? new Attribute(s.hql + "." + column, null, null) : null;
    }

    private Attribute attribute(Column c, Scope scope) {
        Source s = owner(c, scope);
        return s == null ? null : attribute(s, Mapping.norm(c.getColumnName()));
    }

    /** SQL accepts a boolean function as a condition, HQL wants a comparison. */
    private String predicate(Expression e, Scope scope) { return expr(e, scope, null) + (bareFunction(e) ? " = true" : ""); }

    private boolean bareFunction(Expression e) { return major >= 6 && e instanceof Function; }

    private String expr(Expression e, Scope scope, Attribute hint) {
        Writer w = new Writer(scope, hint);
        e.accept(w);
        return w.getBuffer().toString();
    }

    private static final Pattern TIME_UNIT = Pattern.compile("'?\\s*(\\d+)\\s*(second|minute|hour|day|week|month|quarter|year)s?\\s*'?", Pattern.CASE_INSENSITIVE);

    /** Prints expressions, swapping columns for attributes and literals for what the attribute type expects. */
    private final class Writer extends ExpressionDeParser {
        private final Scope scope;
        private Attribute hint;

        Writer(Scope scope, Attribute hint) {
            super(null, new StringBuilder());
            this.scope = scope;
            this.hint = hint;
        }

        private void with(Attribute a, Runnable r) {
            Attribute before = hint;
            hint = a;
            try { r.run(); } finally { hint = before; }
        }

        private Attribute of(Expression... es) {
            for (Expression e : es) {
                while (e instanceof Parenthesis p) e = p.getExpression();
                if (e instanceof Column c) { Attribute a = attribute(c, scope); if (a != null) return a; }
                if (e instanceof CastExpression c && c.getColDataType().getDataType().equalsIgnoreCase("date")) return new Attribute("", "java.time.LocalDate", null);
                if (e instanceof Function f && f.getName().equalsIgnoreCase("date")) return new Attribute("", "java.time.LocalDate", null);
            }
            return null;
        }

        @Override public void visit(Column c) {
            String n = c.getColumnName();
            if (c.getTable() == null || c.getTable().getName() == null) {
                if (n.matches("(?i)true|false")) { buffer.append(n.toLowerCase(Locale.ROOT)); return; }
                if (n.matches("(?i)current_(date|time|timestamp)|localtimestamp")) { buffer.append(n.equalsIgnoreCase("localtimestamp") ? "local datetime" : n.toLowerCase(Locale.ROOT)); return; }
            }
            Attribute a = attribute(c, scope);
            if (a != null) { buffer.append(a.path()); return; }
            if (c.getTable() == null && scope.selectAliases.contains(Mapping.norm(n))) { buffer.append(safe(n)); return; }
            Source s = owner(c, scope);
            notes.add("Colonne « " + c.getFullyQualifiedName() + " » : aucun attribut ne la mappe.");
            buffer.append(s == null ? c.getFullyQualifiedName() : s.hql + "." + n);
        }

        private boolean constant(String raw) {
            if (hint == null || hint.literals() == null) return false;
            String v = hint.literals().get(raw);
            if (v == null) return false;
            // Nested enums: Hibernate 5 loads them by binary name, Hibernate 6+ by source name.
            buffer.append(major >= 6 ? v.replace('$', '.') : v);
            return true;
        }

        @Override public void visit(StringValue v) {
            String s = v.getValue(), type = hint == null ? null : hint.type();
            if (constant(s)) return;
            String quoted = "'" + s + "'";
            if (type != null) {
                if (type.matches("java\\.time\\.(LocalDateTime|Instant|OffsetDateTime|ZonedDateTime)|java\\.util\\.(Date|Calendar)|java\\.sql\\.Timestamp") && s.matches("\\d{4}-\\d\\d-\\d\\d.*")) {
                    String t = s.length() == 10 ? s + " 00:00:00" : s.replace('T', ' ').replaceAll("(Z|[+-]\\d\\d(:?\\d\\d)?)$", "");
                    if (t.length() == 16) t += ":00";
                    if (s.matches(".*T?\\d\\d:\\d\\d.*(Z|[+-]\\d\\d(:?\\d\\d)?)$")) notes.add("Décalage horaire retiré du littéral « " + s + " » : préfère un paramètre.");
                    buffer.append(timestamp(t, type));
                    return;
                }
                if (type.matches("java\\.time\\.LocalDate|java\\.sql\\.Date") && s.matches("\\d{4}-\\d\\d-\\d\\d.*")) { buffer.append(date(s.substring(0, 10))); return; }
                if (type.equals("java.util.UUID") && major >= 6) { buffer.append("cast(").append(quoted).append(" as UUID)"); return; }
                if (type.equals("java.lang.Boolean") || type.equals("boolean")) { if (s.matches("(?i)t|true|f|false")) { buffer.append(s.toLowerCase(Locale.ROOT).startsWith("t")); return; } }
            }
            buffer.append(quoted);
        }

        /** Hibernate 5 hands quoted dates to the database as they are. */
        private String date(String d) { return major < 6 ? "'" + d + "'" : "date " + d; }

        /** With Hibernate 6+, {ts '...'} is shifted to the JVM time zone: use typed literals instead. */
        private String timestamp(String t, String type) {
            if (major < 6) return "'" + t + "'";
            if (type.equals("java.time.LocalDateTime") || type.startsWith("java.util.") || type.startsWith("java.sql.")) return "datetime " + t;
            notes.add("Littéral « " + t + " » interprété en UTC : préfère un paramètre.");
            return "offset datetime " + t + " +00:00";
        }

        @Override public void visit(LongValue v) {
            if (constant(v.getStringValue())) return;
            boolean bool = hint != null && hint.type() != null && hint.type().matches("java\\.lang\\.Boolean|boolean");
            buffer.append(bool && v.getStringValue().matches("[01]") ? String.valueOf(v.getStringValue().equals("1")) : v.getStringValue());
        }

        @Override public void visit(JdbcParameter p) { buffer.append('?').append(p.isUseFixedIndex() ? p.getIndex() : ++positional); }
        @Override public void visit(JdbcNamedParameter p) { buffer.append(':').append(p.getName()); }

        @Override public void visit(EqualsTo e) { with(of(e.getLeftExpression(), e.getRightExpression()), () -> binary(e, "=")); }
        @Override public void visit(NotEqualsTo e) { with(of(e.getLeftExpression(), e.getRightExpression()), () -> binary(e, "<>")); }
        @Override public void visit(GreaterThan e) { with(of(e.getLeftExpression(), e.getRightExpression()), () -> binary(e, ">")); }
        @Override public void visit(GreaterThanEquals e) { with(of(e.getLeftExpression(), e.getRightExpression()), () -> binary(e, ">=")); }
        @Override public void visit(MinorThan e) { with(of(e.getLeftExpression(), e.getRightExpression()), () -> binary(e, "<")); }
        @Override public void visit(MinorThanEquals e) { with(of(e.getLeftExpression(), e.getRightExpression()), () -> binary(e, "<=")); }
        @Override public void visit(AndExpression e) { logical(e, "and"); }
        @Override public void visit(OrExpression e) { logical(e, "or"); }

        private void logical(BinaryExpression e, String op) {
            with(null, () -> {
                e.getLeftExpression().accept(this);
                buffer.append(bareFunction(e.getLeftExpression()) ? " = true " : " ").append(op).append(' ');
                e.getRightExpression().accept(this);
                if (bareFunction(e.getRightExpression())) buffer.append(" = true");
            });
        }

        @Override public void visit(NotExpression e) {
            buffer.append("not ");
            e.getExpression().accept(this);
            if (bareFunction(e.getExpression())) buffer.append(" = true");
        }

        private void binary(BinaryExpression e, String op) {
            e.getLeftExpression().accept(this);
            buffer.append(' ').append(op).append(' ');
            e.getRightExpression().accept(this);
        }

        @Override public void visit(InExpression e) {
            with(of(e.getLeftExpression()), () -> {
                e.getLeftExpression().accept(this);
                buffer.append(e.isNot() ? " not in " : " in ");
                e.getRightExpression().accept(this);
            });
        }

        @Override public void visit(Between e) {
            with(of(e.getLeftExpression()), () -> {
                e.getLeftExpression().accept(this);
                buffer.append(e.isNot() ? " not between " : " between ");
                e.getBetweenExpressionStart().accept(this);
                buffer.append(" and ");
                e.getBetweenExpressionEnd().accept(this);
            });
        }

        @Override public void visit(LikeExpression e) {
            String op = e.getLikeKeyWord().toString().toLowerCase(Locale.ROOT);
            with(null, () -> {
                if (op.equals("ilike") && major < 6) {
                    buffer.append("lower(");
                    e.getLeftExpression().accept(this);
                    buffer.append(e.isNot() ? ") not like lower(" : ") like lower(");
                    e.getRightExpression().accept(this);
                    buffer.append(')');
                } else binary(e, (e.isNot() ? "not " : "") + op);
                if (e.getEscape() != null) { buffer.append(" escape "); e.getEscape().accept(this); }
            });
        }

        @Override public void visit(CaseExpression e) {
            buffer.append("case");
            if (e.getSwitchExpression() != null) { buffer.append(' '); e.getSwitchExpression().accept(this); }
            Attribute on = e.getSwitchExpression() == null ? null : of(e.getSwitchExpression()), outer = hint;
            for (WhenClause w : e.getWhenClauses()) {
                buffer.append(" when ");
                with(on, () -> w.getWhenExpression().accept(this));
                buffer.append(" then ");
                with(outer, () -> w.getThenExpression().accept(this));
            }
            if (e.getElseExpression() != null) { buffer.append(" else "); e.getElseExpression().accept(this); }
            buffer.append(" end");
        }

        @Override public void visit(Function f) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            boolean none = f.getParameters() == null || f.getParameters().isEmpty();
            if (none && n.matches("now|getdate|sysdate|current_timestamp")) { buffer.append("current_timestamp"); return; }
            if (none && n.equals("curdate")) { buffer.append("current_date"); return; }
            if (n.matches("count|sum|avg|min|max|coalesce|nullif|ifnull|nvl|isnull|lower|upper|trim|length|concat|abs|round|exists") || major < 6 || none) {
                if (n.matches("ifnull|nvl|isnull")) f.setName("coalesce");
                with(n.equals("coalesce") || n.equals("nullif") ? hint != null ? hint : of(f.getParameters().toArray(new Expression[0])) : null, () -> super.visit(f));
                return;
            }
            with(null, () -> super.visit(f));
        }

        @Override public void visit(CastExpression e) {
            String sqlType = e.getColDataType().getDataType().toLowerCase(Locale.ROOT).replaceAll("\\s*\\(.*", "");
            if (e.getLeftExpression() instanceof StringValue s && sqlType.matches("date|timestamp.*|datetime")) {
                buffer.append(sqlType.equals("date") ? date(s.getValue()) : timestamp(s.getValue().length() == 10 ? s.getValue() + " 00:00:00" : s.getValue(), "java.time.LocalDateTime"));
                return;
            }
            String type = switch (sqlType) {
                case "text", "varchar", "char", "character varying", "nvarchar", "varchar2", "bpchar" -> "string";
                case "int", "integer", "int4", "signed" -> "integer";
                case "bigint", "int8" -> "long";
                case "smallint", "int2" -> "short";
                case "numeric", "decimal", "number" -> "big_decimal";
                case "float", "double precision", "float8", "double", "real" -> "double";
                case "date" -> major >= 6 ? "LocalDate" : "date";
                case "timestamp", "timestamp without time zone", "datetime" -> major >= 6 ? "LocalDateTime" : "timestamp";
                case "timestamptz", "timestamp with time zone" -> major >= 6 ? "Instant" : "timestamp";
                case "uuid" -> major >= 6 ? "UUID" : "uuid-char";
                case "boolean", "bool" -> "boolean";
                default -> { notes.add("Type SQL « " + e.getColDataType() + " » sans équivalent HQL connu."); yield e.getColDataType().toString(); }
            };
            buffer.append("cast(");
            with(null, () -> e.getLeftExpression().accept(this));
            buffer.append(" as ").append(type).append(')');
        }

        @Override public void visit(IntervalExpression e) {
            Matcher m = TIME_UNIT.matcher(String.valueOf(e.getParameter()) + (e.getIntervalType() == null ? "" : " " + e.getIntervalType()).replace("'", ""));
            Matcher plain = TIME_UNIT.matcher((String.valueOf(e.getParameter()).replace("'", "") + " " + Objects.toString(e.getIntervalType(), "")).trim());
            if (major >= 6 && (m.matches() || plain.matches())) {
                Matcher x = plain.matches() ? plain : m;
                buffer.append(x.group(1)).append(' ').append(x.group(2).toLowerCase(Locale.ROOT));
            } else {
                notes.add("INTERVAL sans équivalent direct ici : calcule la date en Java et passe-la en paramètre.");
                buffer.append(e);
            }
        }

        @Override public void visit(ParenthesedSelect s) { buffer.append('(').append(oneLine(select(s.getSelect(), scope, false))).append(')'); }
        @Override public void visit(ExistsExpression e) {
            buffer.append(e.isNot() ? "not exists " : "exists ");
            e.getRightExpression().accept(this);
        }
        @Override public void visit(Select s) { if (s instanceof ParenthesedSelect p) visit(p); else buffer.append(select(s, scope, false)); }
        @Override public void visit(JsonExpression e) { notes.add("Opérateur JSON sans équivalent HQL : garde une requête native."); buffer.append(e); }
        @Override public void visit(JsonOperator e) { notes.add("Opérateur JSON sans équivalent HQL : garde une requête native."); buffer.append(e); }
        @Override public void visit(RegExpMatchOperator e) { notes.add("Expression régulière SQL sans équivalent HQL portable."); super.visit(e); }
    }
}
