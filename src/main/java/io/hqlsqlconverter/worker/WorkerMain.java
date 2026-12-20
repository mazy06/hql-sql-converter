package io.hqlsqlconverter.worker;

import java.io.*;
import java.nio.file.Path;
import java.util.*;

/** Child process: one request in, one answer out, as serialized collections of strings. */
public final class WorkerMain {
    private static ProjectScan scan;
    private static HibernateBoot boot;
    private static HqlCompiler compiler;

    public static void main(String[] args) throws Exception {
        ObjectOutputStream out = new ObjectOutputStream(new BufferedOutputStream(System.out));
        out.flush();
        System.setOut(System.err);
        ObjectInputStream in = new ObjectInputStream(new BufferedInputStream(System.in));
        while (true) {
            Map<String, Object> request;
            try { request = cast(in.readObject()); } catch (EOFException e) { System.exit(0); return; }
            Map<String, Object> answer = new LinkedHashMap<>();
            try {
                answer.putAll("load".equals(request.get("op")) ? load(request) : compile(request));
            } catch (Throwable t) {
                t.printStackTrace();
                answer.put("error", message(t));
            }
            out.writeObject(plain(answer));
            out.flush();
            out.reset();
        }
    }

    private static Map<String, Object> load(Map<String, Object> r) throws Exception {
        ClassLoader cl = WorkerMain.class.getClassLoader();
        List<String> roots = cast(r.get("roots"));
        scan = new ProjectScan(roots.stream().map(Path::of).toList(), cl);
        if (scan.mapped.isEmpty() && scan.mappingFiles.isEmpty()) throw new IllegalStateException("Aucune entité trouvée. Le projet est-il compilé ?");
        Map<String, String> settings = r.get("settings") == null ? Map.of() : cast(r.get("settings"));
        boot = new HibernateBoot(scan, (String) r.get("db"), settings, cl);
        compiler = new HqlCompiler(boot);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", boot.version);
        out.put("db", boot.db);
        out.put("entities", new Metamodel(boot).export());
        out.put("filters", compiler.filters());
        out.put("queries", scan.queries(cl));
        out.put("warnings", boot.warnings);
        return out;
    }

    private static Map<String, Object> compile(Map<String, Object> r) throws Exception {
        if (compiler == null) throw new IllegalStateException("Aucun projet chargé.");
        return compiler.compile((String) r.get("hql"), (String) r.get("entity"), cast(r.get("params")), cast(r.get("filters")),
                (String) r.get("tenant"), (Integer) r.get("limit"), (Integer) r.get("offset"));
    }

    private static String message(Throwable t) {
        Set<String> parts = new LinkedHashSet<>();
        for (Throwable c = t; c != null && parts.size() < 5; c = c.getCause()) {
            String m = c.getMessage() == null ? c.getClass().getSimpleName() : c instanceof LinkageError ? c.toString() : c.getMessage();
            if (parts.stream().noneMatch(p -> p.contains(m))) parts.add(m);
        }
        return String.join("\n→ ", parts);
    }

    /** Only JDK collections and strings cross the process boundary. */
    private static Object plain(Object o) {
        if (o instanceof Map<?, ?> m) {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), plain(v)));
            return out;
        }
        if (o instanceof Collection<?> c) {
            ArrayList<Object> out = new ArrayList<>();
            c.forEach(v -> out.add(plain(v)));
            return out;
        }
        return o == null || o instanceof Boolean || o instanceof Integer ? o : o.toString();
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object o) { return (T) o; }
}
