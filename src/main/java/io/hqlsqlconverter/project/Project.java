package io.hqlsqlconverter.project;

import io.hqlsqlconverter.sql.SqlToHql;
import io.hqlsqlconverter.worker.WorkerMain;
import java.io.*;
import java.net.URISyntaxException;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** A loaded project: owns the worker process and offers both conversions. */
public final class Project implements AutoCloseable {
    public record Options(Path path, String db, Path jdk, boolean compile, Map<String, String> settings) {}

    public record Request(String query, String entity, Map<String, String> params, Map<String, Map<String, String>> filters, String tenant, Integer limit, Integer offset) {
        public Request(String query) { this(query, null, Map.of(), Map.of(), null, null, null); }
    }

    /** check: the SQL Hibernate generates from the proposed HQL; error: why Hibernate refused it. */
    public record Back(String hql, List<String> notes, String check, String error) {}

    private final Process process;
    private final ObjectOutputStream out;
    private final ObjectInputStream in;
    private final Path temp;
    private final Map<String, Object> info;

    public static Project load(Options o, Consumer<String> log) throws IOException, InterruptedException {
        BuildTool.Layout layout = new BuildTool(o.jdk(), o.compile(), log).resolve(o.path());
        log.accept("Démarrage d'Hibernate…");
        return new Project(layout, o);
    }

    private Project(BuildTool.Layout layout, Options o) throws IOException {
        temp = layout.temp();
        Path self;
        try { self = Path.of(WorkerMain.class.getProtectionDomain().getCodeSource().getLocation().toURI()); } catch (URISyntaxException e) { throw new IOException(e); }
        List<String> cp = new ArrayList<>(layout.classpath().stream().map(Path::toString).toList());
        cp.add(self.toString());
        // An argument file avoids the Windows command-line length limit.
        Path args = temp.resolve("worker.args");
        Files.writeString(args, "-cp \"" + String.join(File.pathSeparator, cp).replace("\\", "\\\\") + "\"\n",
                BuildTool.WINDOWS ? Charset.forName(System.getProperty("native.encoding")) : StandardCharsets.UTF_8);
        Path home = o.jdk() != null ? o.jdk() : Path.of(System.getProperty("java.home"));
        Path java = home.resolve(BuildTool.WINDOWS ? "bin/java.exe" : "bin/java");
        process = new ProcessBuilder(java.toString(), "-Xmx1g", "-Djava.awt.headless=true", "-Dnet.bytebuddy.experimental=true",
                "--add-opens", "java.base/java.lang=ALL-UNNAMED", "@" + args, WorkerMain.class.getName())
                .directory(temp.toFile()).redirectError(temp.resolve("worker.log").toFile()).start();
        try {
            in = new ObjectInputStream(new BufferedInputStream(process.getInputStream()));
            in.setObjectInputFilter(ObjectInputFilter.Config.createFilter("java.util.*;java.lang.*;!*"));
            out = new ObjectOutputStream(new BufferedOutputStream(process.getOutputStream()));
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("op", "load");
            r.put("roots", new ArrayList<>(layout.roots().stream().map(Path::toString).toList()));
            r.put("db", o.db());
            r.put("settings", new LinkedHashMap<>(o.settings()));
            info = send(r);
        } catch (IOException e) {
            String why = e instanceof EOFException ? log() : e.getMessage();
            close();
            throw new IOException(why, e);
        }
    }

    private String log() {
        try {
            String s = Files.readString(temp.resolve("worker.log"));
            if (s.contains("UnsupportedClassVersionError")) return "Le projet demande une version de Java plus récente. Indique le bon JDK dans les options.";
            return "Le processus Hibernate s'est arrêté :\n" + s.substring(0, Math.min(1500, s.length()));
        } catch (IOException e) { return "Le processus Hibernate s'est arrêté."; }
    }

    private synchronized Map<String, Object> send(Map<String, Object> request) throws IOException {
        out.writeObject(request);
        out.flush();
        out.reset();
        try {
            Map<String, Object> answer = cast(in.readObject());
            if (answer.get("error") != null) {
                String e = answer.get("error").toString();
                throw new IOException(e.contains("UnsupportedClassVersionError") ? "Le projet demande une version de Java plus récente. Indique le bon JDK dans les options.\n→ " + e : e);
            }
            return answer;
        } catch (ClassNotFoundException e) { throw new IOException(e); }
    }

    public Map<String, Object> info() { return info; }
    public String version() { return (String) info.get("version"); }
    public String db() { return (String) info.get("db"); }
    public List<Map<String, Object>> entities() { return cast(info.get("entities")); }
    public List<Map<String, Object>> queries() { return cast(info.get("queries")); }
    public List<Map<String, Object>> filters() { return cast(info.get("filters")); }
    public List<String> warnings() { return cast(info.get("warnings")); }

    /** Answer keys: sql, jdbcSql, hql, params, warnings. */
    public Map<String, Object> toSql(Request q) throws IOException {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("op", "compile");
        r.put("hql", q.query());
        r.put("entity", q.entity());
        r.put("params", new LinkedHashMap<>(q.params()));
        LinkedHashMap<String, Object> filters = new LinkedHashMap<>();
        q.filters().forEach((k, v) -> filters.put(k, new LinkedHashMap<>(v)));
        r.put("filters", filters);
        r.put("tenant", q.tenant());
        r.put("limit", q.limit());
        r.put("offset", q.offset());
        return send(r);
    }

    /** Translates SQL, then has the project's Hibernate compile the result. */
    public Back toHql(String sql) {
        SqlToHql.Result r = new SqlToHql(entities(), version()).translate(sql);
        try {
            List<String> check = cast(toSql(new Request(r.hql(), null, Map.of(), Map.of(), null, r.limit(), r.offset())).get("sql"));
            return new Back(r.hql(), r.notes(), String.join(";\n\n", check), null);
        } catch (IOException e) { return new Back(r.hql(), r.notes(), null, e.getMessage()); }
    }

    @Override public void close() {
        process.destroy();
        try { if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        try (Stream<Path> files = Files.walk(temp)) {
            files.sorted(Comparator.reverseOrder()).forEach(f -> { try { Files.deleteIfExists(f); } catch (IOException ignored) { } });
        } catch (IOException ignored) { }
    }

    @SuppressWarnings("unchecked")
    private static <T> T cast(Object o) { return (T) o; }
}
