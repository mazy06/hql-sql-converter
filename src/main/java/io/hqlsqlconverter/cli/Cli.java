package io.hqlsqlconverter.cli;

import io.hqlsqlconverter.project.Project;
import io.hqlsqlconverter.sql.Format;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

public final class Cli {
    private static final String HELP = """
        HQL SQL Converter : HQL ⇄ SQL avec les entités et le Hibernate de ton projet.

          hql-sql-converter                                  ouvre l'interface
          hql-sql-converter hql2sql --project DIR "from ..."
          hql-sql-converter sql2hql --project DIR "select ..."
          hql-sql-converter list    --project DIR            liste les @Query, @NamedQuery et méthodes Spring Data
          hql-sql-converter check   --project DIR            teste la conversion de toutes ces requêtes

        --project DIR|JAR    racine Maven ou Gradle, ou JAR/WAR (dossier courant par défaut)
        --db NOM             postgresql, mysql, mariadb, oracle, sqlserver, h2 (détecté par défaut)
        --jdk DIR            JDK à utiliser pour le projet
        --no-compile         utilise les classes déjà compilées
        --param nom=valeur   valeur d'un paramètre ; liste séparée par des virgules
        --filter f:nom=val   active un filtre Hibernate ; --filter f s'il n'a pas de paramètre
        --tenant ID          identifiant pour la multi-location d'Hibernate
        --limit N --offset N
        --set cle=valeur     réglage Hibernate supplémentaire
        Utilise - à la place de la requête pour la lire sur l'entrée standard.
        """;

    private final PrintStream out, err;

    public Cli(PrintStream out, PrintStream err) {
        this.out = new PrintStream(out, true, StandardCharsets.UTF_8);
        this.err = new PrintStream(err, true, StandardCharsets.UTF_8);
    }

    public int run(String... args) {
        String command = args[0], db = null, jdk = null, tenant = null, query = null;
        String project = ".";
        boolean compile = true;
        Integer limit = null, offset = null;
        Map<String, String> params = new LinkedHashMap<>(), settings = new LinkedHashMap<>();
        Map<String, Map<String, String>> filters = new LinkedHashMap<>();
        try {
            if (!Set.of("hql2sql", "sql2hql", "list", "check").contains(command)) { out.print(HELP); return command.matches("-h|--help|help") ? 0 : 2; }
            for (int i = 1; i < args.length; i++) {
                String a = args[i];
                if (a.equals("--no-compile")) { compile = false; continue; }
                if (!a.startsWith("--")) { query = a; continue; }
                if (i + 1 == args.length) throw new IllegalArgumentException("Valeur manquante après " + a);
                String v = args[++i];
                switch (a) {
                    case "--project" -> project = v;
                    case "--db" -> db = v;
                    case "--jdk" -> jdk = v;
                    case "--tenant" -> tenant = v;
                    case "--limit" -> limit = Integer.valueOf(v);
                    case "--offset" -> offset = Integer.valueOf(v);
                    case "--param" -> pair(v, params);
                    case "--set" -> pair(v, settings);
                    case "--filter" -> {
                        String[] f = v.split(":", 2);
                        Map<String, String> values = filters.computeIfAbsent(f[0], k -> new LinkedHashMap<>());
                        if (f.length > 1) pair(f[1], values);
                    }
                    default -> throw new IllegalArgumentException("Option inconnue : " + a);
                }
            }
            if ("-".equals(query)) query = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
            if (command.endsWith("ql") && (query == null || query.isBlank())) throw new IllegalArgumentException("Requête manquante.");
            try (Project p = Project.load(new Project.Options(Path.of(project), db, jdk == null ? null : Path.of(jdk), compile, settings), err::println)) {
                err.println("Hibernate " + p.version() + ", " + p.db() + ", " + p.entities().size() + " entités");
                p.warnings().forEach(w -> err.println("Attention : " + w));
                return switch (command) {
                    case "hql2sql" -> toSql(p, new Project.Request(query, null, params, filters, tenant, limit, offset));
                    case "sql2hql" -> toHql(p, query);
                    case "list" -> { for (var q : p.queries()) out.println(q.get("label") + (Boolean.TRUE.equals(q.get("native")) ? "  [SQL]" : "  [HQL]") + (q.get("limit") == null ? "" : "  limite " + q.get("limit")) + "\n  " + q.get("query").toString().replaceAll("\\s+", " ")); yield 0; }
                    default -> check(p, tenant);
                };
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        } catch (IOException | RuntimeException e) {
            err.println("Erreur : " + e.getMessage());
            return 1;
        }
    }

    private static void pair(String text, Map<String, String> into) {
        int i = text.indexOf('=');
        if (i < 1) throw new IllegalArgumentException("Format attendu nom=valeur : " + text);
        into.put(text.substring(0, i), text.substring(i + 1));
    }

    @SuppressWarnings("unchecked")
    private int toSql(Project p, Project.Request r) throws IOException {
        Map<String, Object> a = p.toSql(r);
        for (String s : (List<String>) a.get("sql")) out.println(Format.sql(s) + ";");
        for (Object w : (List<Object>) a.get("warnings")) err.println("Attention : " + w);
        return 0;
    }

    private int toHql(Project p, String sql) {
        Project.Back b = p.toHql(sql);
        out.println(b.hql());
        b.notes().forEach(n -> err.println("Note : " + n));
        err.println(b.error() == null ? "Vérifié : Hibernate accepte ce HQL. SQL régénéré :\n" + Format.sql(b.check()) : "Refusé par Hibernate :\n" + b.error());
        return b.error() == null ? 0 : 1;
    }

    private int check(Project p, String tenant) {
        int[] ok = new int[2], total = new int[2];
        for (var q : p.queries()) {
            int kind = Boolean.TRUE.equals(q.get("native")) ? 1 : 0;
            total[kind]++;
            String error;
            try {
                if (kind == 1) error = p.toHql(q.get("query").toString()).error();
                else { p.toSql(new Project.Request(q.get("query").toString(), (String) q.get("entity"), Map.of(), Map.of(), tenant, (Integer) q.get("limit"), null)); error = null; }
            } catch (IOException | RuntimeException e) { error = String.valueOf(e.getMessage()); }
            if (error == null) ok[kind]++;
            else out.println((kind == 1 ? "SQL → HQL  " : "HQL → SQL  ") + q.get("label") + "\n    " + error.lines().findFirst().orElse(""));
        }
        out.printf("HQL → SQL : %d/%d   SQL natif → HQL : %d/%d%n", ok[0], total[0], ok[1], total[1]);
        return ok[0] == total[0] ? 0 : 1;
    }
}
