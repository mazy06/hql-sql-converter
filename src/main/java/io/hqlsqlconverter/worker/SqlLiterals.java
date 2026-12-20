package io.hqlsqlconverter.worker;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.text.SimpleDateFormat;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/** Turns bound values into SQL literals and puts them in place of the JDBC "?". */
final class SqlLiterals {
    private final String db;

    SqlLiterals(String db) { this.db = db; }

    String literal(FakeJdbc.Bind b) {
        if (b == null || b.isNull()) return "null";
        return literal(b.value(), b.calendar());
    }

    private String literal(Object v, Calendar cal) {
        if (v == null) return "null";
        if (v instanceof Boolean x) return db.equals("oracle") || db.equals("sqlserver") ? (x ? "1" : "0") : x.toString();
        if (v instanceof BigDecimal x) return x.toPlainString();
        if (v instanceof Number) return v.toString();
        if (v instanceof java.sql.Date d) return temporal("date", d.toString());
        if (v instanceof java.sql.Time t) return temporal("time", t.toString());
        if (v instanceof Timestamp t) {
            if (cal == null) return temporal("timestamp", trim(t.toString()));
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
            f.setTimeZone(cal.getTimeZone());
            String nanos = t.getNanos() == 0 ? "" : "." + String.format("%09d", t.getNanos()).replaceAll("0+$", "");
            return temporal("timestamp", f.format(t) + nanos);
        }
        if (v instanceof LocalDate d) return temporal("date", d.toString());
        if (v instanceof LocalTime t) return temporal("time", t.format(DateTimeFormatter.ISO_LOCAL_TIME));
        if (v instanceof LocalDateTime t) return temporal("timestamp", local(t));
        if (v instanceof Instant i) return literal(i.atOffset(ZoneOffset.UTC), null);
        if (v instanceof ZonedDateTime z) return literal(z.toOffsetDateTime(), null);
        if (v instanceof OffsetDateTime o) {
            String offset = o.getOffset().equals(ZoneOffset.UTC) ? "+00:00" : o.getOffset().getId();
            boolean named = db.equals("postgresql") || db.equals("h2");
            return temporal(named ? "timestamp with time zone" : "timestamp", local(o.toLocalDateTime()) + offset);
        }
        if (v instanceof byte[] bytes) {
            String hex = HexFormat.of().formatHex(bytes);
            return switch (db) {
                case "postgresql" -> "'\\x" + hex + "'";
                case "sqlserver" -> "0x" + hex;
                case "oracle" -> "hextoraw('" + hex + "')";
                default -> "x'" + hex + "'";
            };
        }
        if (v instanceof java.sql.Array a) {
            try {
                List<String> items = new ArrayList<>();
                for (Object o : (Object[]) a.getArray()) items.add(literal(o, null));
                String body = "array[" + String.join(", ", items) + "]";
                return db.equals("postgresql") ? body + "::" + a.getBaseTypeName() + "[]" : body;
            } catch (java.sql.SQLException e) { return "null"; }
        }
        String s = v.toString().replace("'", "''");
        if (db.equals("mysql") || db.equals("mariadb")) s = s.replace("\\", "\\\\");
        return "'" + s + "'";
    }

    private String temporal(String keyword, String text) {
        return db.equals("sqlserver") ? "'" + text + "'" : keyword + " '" + text + "'";
    }

    private static String local(LocalDateTime t) {
        return t.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + (t.getNano() == 0 ? "" : "." + String.format("%09d", t.getNano()).replaceAll("0+$", ""));
    }

    private static String trim(String ts) { return ts.endsWith(".0") ? ts.substring(0, ts.length() - 2) : ts; }

    /** Replaces each JDBC marker, skipping strings, quoted identifiers and comments. */
    static String inline(String sql, List<String> values) {
        StringBuilder out = new StringBuilder();
        int index = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            int end = -1;
            if (c == '\'' || c == '"' || c == '`') end = sql.indexOf(c, i + 1);
            else if (c == '-' && sql.startsWith("--", i)) end = sql.indexOf('\n', i);
            else if (c == '/' && sql.startsWith("/*", i)) { end = sql.indexOf("*/", i); if (end >= 0) end++; }
            else if (c == '?' && sql.startsWith("??", i)) { out.append('?'); i++; continue; }
            else if (c == '?') { out.append(index < values.size() ? values.get(index) : "?"); index++; continue; }
            if (end > i) { out.append(sql, i, end + 1); i = end; } else out.append(c);
        }
        return out.toString();
    }
}
