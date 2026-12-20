package io.hqlsqlconverter.worker;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import javax.sql.DataSource;

/** A JDBC driver made of proxies: records SQL and bound values, never talks to a database. */
final class FakeJdbc {
    static final class Recorded {
        final String sql;
        final TreeMap<Integer, Bind> binds = new TreeMap<>();
        boolean executed;
        Recorded(String sql) { this.sql = sql; }
    }

    record Bind(Object value, Calendar calendar, boolean isNull) {}

    private final List<Recorded> statements = new ArrayList<>();

    void reset() { statements.clear(); }

    List<Recorded> executed() { return statements.stream().filter(s -> s.executed).toList(); }

    DataSource dataSource() {
        return proxy(DataSource.class, (p, m, a) -> m.getName().equals("getConnection") ? connection() : fallback(p, m, a));
    }

    private Connection connection() {
        boolean[] autoCommit = {true};
        return proxy(Connection.class, (p, m, a) -> switch (m.getName()) {
            case "prepareStatement", "prepareCall" -> statement((Class<?>) m.getReturnType(), (String) a[0], (Connection) p);
            case "createStatement" -> statement(Statement.class, null, (Connection) p);
            case "getMetaData" -> proxy(DatabaseMetaData.class, FakeJdbc::fallback);
            case "createArrayOf" -> array((Object[]) a[1], (String) a[0]);
            case "getAutoCommit" -> autoCommit[0];
            case "setAutoCommit" -> { autoCommit[0] = (Boolean) a[0]; yield null; }
            case "isValid" -> true;
            case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
            default -> fallback(p, m, a);
        });
    }

    private Object statement(Class<?> type, String sql, Connection c) {
        Recorded[] current = {sql == null ? null : new Recorded(sql)};
        if (sql != null) statements.add(current[0]);
        return proxy(type, (p, m, a) -> {
            String n = m.getName();
            if (n.startsWith("execute") || n.equals("addBatch")) {
                if (a != null && a.length > 0 && a[0] instanceof String s) {
                    current[0] = new Recorded(s);
                    statements.add(current[0]);
                }
                if (current[0] != null) current[0].executed = true;
                if (m.getReturnType() == ResultSet.class) return emptyResult();
                return fallback(p, m, a);
            }
            if (n.equals("getResultSet") || n.equals("getGeneratedKeys")) return emptyResult();
            if (n.equals("getConnection")) return c;
            if (n.startsWith("set") && a != null && a.length >= 2 && a[0] instanceof Integer i && current[0] != null) {
                Calendar cal = a.length > 2 && a[2] instanceof Calendar k ? k : null;
                boolean isNull = n.equals("setNull") || a[1] == null;
                current[0].binds.put(i, new Bind(isNull ? null : a[1], cal, isNull));
                return null;
            }
            return fallback(p, m, a);
        });
    }

    /** A statement only used to see how a Hibernate type writes a value. */
    PreparedStatement probe(Recorded into) {
        Object st = statement(PreparedStatement.class, "probe", connection());
        Recorded r = statements.remove(statements.size() - 1);
        return proxy(PreparedStatement.class, (p, m, a) -> {
            Object out = m.invoke(st, a);
            into.binds.clear();
            into.binds.putAll(r.binds);
            return out;
        });
    }

    private static java.sql.Array array(Object[] values, String type) {
        return proxy(java.sql.Array.class, (p, m, a) -> switch (m.getName()) {
            case "getArray" -> values;
            case "getBaseTypeName" -> type;
            default -> fallback(p, m, a);
        });
    }

    private static ResultSet emptyResult() {
        return proxy(ResultSet.class, (p, m, a) -> m.getName().equals("getMetaData")
                ? proxy(ResultSetMetaData.class, FakeJdbc::fallback) : fallback(p, m, a));
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<?> type, InvocationHandler h) {
        return (T) Proxy.newProxyInstance(FakeJdbc.class.getClassLoader(), new Class<?>[]{type}, h);
    }

    static Object fallback(Object proxy, Method m, Object[] args) {
        switch (m.getName()) {
            case "equals": return proxy == args[0];
            case "hashCode": return System.identityHashCode(proxy);
            case "toString": return "FakeJdbc";
            case "unwrap": return ((Class<?>) args[0]).isInstance(proxy) ? proxy : null;
            default:
        }
        Class<?> r = m.getReturnType();
        if (r == boolean.class) return false;
        if (r == int.class) return 0;
        if (r == long.class) return 0L;
        if (r == short.class) return (short) 0;
        if (r == byte.class) return (byte) 0;
        if (r == float.class) return 0f;
        if (r == double.class) return 0d;
        if (r == String.class) return "";
        return null;
    }
}
