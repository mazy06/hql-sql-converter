package io.hqlsqlconverter.sql;

import java.util.regex.*;

/** Light SQL layout: one clause per line, nested queries left as they are. */
public final class Format {
    private static final Pattern TOKEN = Pattern.compile("'(?:[^']|'')*'|\"[^\"]*\"|[()]|\\s+(?=(?:from|where|(?:(?:left|right|full|inner|cross)\\s+(?:outer\\s+)?)?join|group by|having|order by|limit|offset|fetch first|union|set|values)\\b)|\\s+(?=(?:and|or)\\b)", Pattern.CASE_INSENSITIVE);

    private Format() {}

    public static String sql(String sql) {
        StringBuilder out = new StringBuilder();
        Matcher m = TOKEN.matcher(sql);
        int depth = 0, last = 0;
        boolean between = false;
        while (m.find()) {
            String t = m.group();
            String gap = sql.substring(last, m.start());
            if (gap.matches("(?is).*\\bbetween\\b.*")) between = true;
            out.append(gap);
            last = m.end();
            if (t.equals("(")) depth++;
            if (t.equals(")")) depth--;
            if (!t.isBlank() || depth > 0) { out.append(t); continue; }
            boolean and = sql.regionMatches(true, m.end(), "and", 0, 3), or = sql.regionMatches(true, m.end(), "or", 0, 2) && !sql.regionMatches(true, m.end(), "order", 0, 5);
            if (and && between) { out.append(' '); between = false; }
            else out.append(and || or ? "\n  " : "\n");
        }
        return out.append(sql.substring(last)).toString();
    }
}
